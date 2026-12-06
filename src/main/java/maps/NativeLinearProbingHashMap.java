package maps;

import hashing.HashCodeComputer;
import internal.AsciiString;
import internal.DataPayload;
import internal.FixedSizeQueue;

import static internal.UnsafeAccess.bytesEqual;
import static sun.misc.Unsafe.ARRAY_BYTE_BASE_OFFSET;

/**
 * Linear probing that keeps a reference to the key's bytes next to the payload, so a hit skips
 * {@code DataPayload -> AsciiString}:
 * <ul>
 *     <li>{@code meta[i] = len << 32 | hash}; 0 marks an empty slot (a stored hash is never 0). A miss or a mismatch reads
 *     only {@code meta}.</li>
 *     <li>{@code refs[2i] = payload, refs[2i + 1] = key bytes}: one line holds both, so a hit costs
 *     {@code meta -> refs -> byte[]}.</li>
 *     <li>Backward-shift deletion uses the stored hash: no key is read and no hash is recomputed.</li>
 * </ul>
 * shortcut: the stored {@code byte[]} is the key's own array; if a stored key is appended to and reallocates, lookups
 * miss it. Keys are immutable once stored here; copy the bytes if that ever changes.
 */
public class NativeLinearProbingHashMap implements Cache {
    public static final int MIN_CAPACITY = 16;
    public static final int DEFAULT_LOAD_FACTOR = 50;

    private final HashCodeComputer hashCodeComputer;
    private final int loadFactor;
    private final FixedSizeQueue<DataPayload> inactiveDataQueue; // contains most recent inactive orders

    private long[] meta;    // len << 32 | hash per slot, 0 for a free slot
    private Object[] refs;  // [payload, key bytes] per slot
    private int lengthMask;
    private int threshold;
    private int count;

    public NativeLinearProbingHashMap(int activeDataCount, int maxInactiveDataCount, HashCodeComputer hashCodeComputer) {
        this(hashCodeComputer, LinearProbingHashMap.defaultTableCapacity(activeDataCount, maxInactiveDataCount),
                maxInactiveDataCount, DEFAULT_LOAD_FACTOR);
    }

    /** A map with exactly {@code tableCapacity} slots, resized only when the load reaches {@code maxLoadFactorPercent}%. */
    public static NativeLinearProbingHashMap withTableCapacity(int tableCapacity, int maxInactiveDataCount,
                                                               HashCodeComputer hashCodeComputer, int maxLoadFactorPercent) {
        return new NativeLinearProbingHashMap(hashCodeComputer, tableCapacity, maxInactiveDataCount, maxLoadFactorPercent);
    }

    protected NativeLinearProbingHashMap(HashCodeComputer hashCodeComputer, int tableCapacity, int maxInactiveDataCount,
                                         int maxLoadFactorPercent) {
        if (tableCapacity < MIN_CAPACITY || Integer.bitCount(tableCapacity) != 1)
            throw new IllegalArgumentException("tableCapacity must be a power of 2 and >= " + MIN_CAPACITY + ": " + tableCapacity);
        if (maxLoadFactorPercent <= 0 || maxLoadFactorPercent >= 100)
            throw new IllegalArgumentException("loadFactor must be in (0, 100): " + maxLoadFactorPercent);

        this.hashCodeComputer = hashCodeComputer;
        this.loadFactor = maxLoadFactorPercent;
        this.inactiveDataQueue = new FixedSizeQueue<>(maxInactiveDataCount);
        allocTable(tableCapacity);
    }

    private void allocTable(int cap) {
        meta = new long[cap];
        refs = new Object[cap * 2];
        lengthMask = cap - 1;
        threshold = Math.max(1, Math.min(cap - 1, (int) ((long) cap * loadFactor / 100)));
    }

    private static long meta(int hash, int len) {
        return ((long) len << 32) | (hash & 0xFFFF_FFFFL);
    }

    /** The key's hash as stored: never 0, which marks an empty slot. */
    private int storedHash(AsciiString key) {
        final int hash = hashCodeComputer.hashCode(key);
        return (hash == 0) ? 1 : hash;
    }

    private int hashIndex(int hash) {
        return HashCodeComputer.computeModPowerOfTwoHashCode(hash, lengthMask + 1);
    }

    /** @return the slot holding the key, or {@code ~slot} of the empty slot that ends its probe sequence */
    private int find(int hash, AsciiString key) {
        final long[] m = meta;
        final long expected = meta(hash, key.getLength());
        for (int idx = hashIndex(hash); ; idx = (idx + 1) & lengthMask) {
            final long cur = m[idx];
            if (cur == 0)
                return ~idx;
            if (cur == expected && bytesEqual(key.getArray(), key.getAddress(),
                    refs[2 * idx + 1], ARRAY_BYTE_BASE_OFFSET, key.getLength()))
                return idx;
        }
    }

    private void store(int idx, long m, DataPayload entry, byte[] keyBytes) {
        meta[idx] = m;
        refs[2 * idx] = entry;
        refs[2 * idx + 1] = keyBytes;
        entry.setInCachePosition(idx);
    }

    @Override
    public boolean putIfEmpty(DataPayload entry) {
        if (count >= threshold)
            resizeTable((lengthMask + 1) * 2);

        final AsciiString key = entry.getKey();
        final int hash = storedHash(key);
        final int idx = find(hash, key);
        if (idx >= 0)
            return false;

        store(~idx, meta(hash, key.getLength()), entry, key.getArray());
        count++;
        return true;
    }

    @Override
    public DataPayload get(AsciiString key) {
        final int idx = find(storedHash(key), key);
        return (idx < 0) ? null : (DataPayload) refs[2 * idx];
    }

    @Override
    public void deactivate(DataPayload entry) {
        assert get(entry.getKey()) != null;

        if (inactiveDataQueue.isFull())
            free(inactiveDataQueue.take().getInCachePosition());
        inactiveDataQueue.put(entry);
    }

    private void free(int idx) {
        final long[] m = meta;
        final Object[] r = refs;

        ((DataPayload) r[2 * idx]).setInCachePosition(-1);
        count--;

        int hole = idx;
        for (int cur = (idx + 1) & lengthMask; ; cur = (cur + 1) & lengthMask) {
            final long cm = m[cur];
            if (cm == 0)
                break;
            final int probeDistance = (cur - hashIndex((int) cm)) & lengthMask;
            final int holeDistance = (cur - hole) & lengthMask;
            if (probeDistance >= holeDistance) { // the hole lies in [home, cur): the entry may move into it
                store(hole, cm, (DataPayload) r[2 * cur], (byte[]) r[2 * cur + 1]);
                hole = cur;
            }
        }
        m[hole] = 0;
        r[2 * hole] = null;
        r[2 * hole + 1] = null;
    }

    /** Rehashes from the stored hashes: no key is read and no hash is recomputed. */
    private void resizeTable(int newCapacity) {
        final long[] oldMeta = meta;
        final Object[] oldRefs = refs;

        allocTable(newCapacity);
        for (int i = 0; i < oldMeta.length; i++) {
            final long m = oldMeta[i];
            if (m == 0)
                continue;
            int idx = hashIndex((int) m);
            while (meta[idx] != 0)
                idx = (idx + 1) & lengthMask;
            store(idx, m, (DataPayload) oldRefs[2 * i], (byte[]) oldRefs[2 * i + 1]);
        }
    }

    @Override
    public int capacity() {
        return lengthMask + 1;
    }

    @Override
    public int size() {
        return count;
    }
}
