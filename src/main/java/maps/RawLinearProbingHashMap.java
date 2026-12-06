package maps;

import hashing.HashCodeComputer;
import internal.AsciiString;
import internal.DataPayload;
import internal.FixedSizeQueue;

import java.lang.ref.Cleaner;

import static internal.UnsafeAccess.UNSAFE;
import static internal.UnsafeAccess.bytesEqual;

/**
 * Linear probing with the whole key copied into the table: one off-heap block per slot,
 * {@code [hash:int, len:int, key bytes]}, block size = next power of 2 of {@code maxKeyLength + 8}, aligned to a cache line.
 * <ul>
 *     <li>A miss or a mismatch reads only the block (hash and length in one {@code long}); {@code hash == 0} marks an empty
 *     slot, so probing never touches {@code entries}.</li>
 *     <li>A hit compares the key inside the block: no dereference; {@code entries[slot]} is read only to return the payload.</li>
 *     <li>Backward-shift deletion moves blocks using the stored hash: no key is read and no hash is recomputed.</li>
 * </ul>
 * Keys longer than {@code maxKeyLength} are rejected by {@link #putIfEmpty}.
 */
public class RawLinearProbingHashMap implements Cache {
    public static final int MIN_CAPACITY = 16;
    public static final int DEFAULT_LOAD_FACTOR = 50;
    public static final int DEFAULT_MAX_KEY_LENGTH = 56; // 64 B blocks

    private static final int HEADER = 8; // hash:int, len:int
    private static final int CACHE_LINE = 64;
    private static final Cleaner CLEANER = Cleaner.create();

    private final HashCodeComputer hashCodeComputer;
    private final int loadFactor;
    private final int maxKeyLength;
    private final int blockShift;
    private final FixedSizeQueue<DataPayload> inactiveDataQueue; // contains most recent inactive orders
    private final OffHeap memory = new OffHeap();

    private long base;              // cache-line aligned address of block 0
    private DataPayload[] entries;  // payload per slot
    private int lengthMask;
    private int threshold;
    private int count;

    /** Owns the off-heap table, so that it is freed when the map is collected. */
    private static final class OffHeap implements Runnable {
        long address;

        @Override
        public void run() {
            UNSAFE.freeMemory(address);
        }
    }

    public RawLinearProbingHashMap(int activeDataCount, int maxInactiveDataCount, HashCodeComputer hashCodeComputer) {
        this(hashCodeComputer, LinearProbingHashMap.defaultTableCapacity(activeDataCount, maxInactiveDataCount),
                maxInactiveDataCount, DEFAULT_LOAD_FACTOR, DEFAULT_MAX_KEY_LENGTH);
    }

    /** A map with exactly {@code tableCapacity} slots, resized only when the load reaches {@code maxLoadFactorPercent}%. */
    public static RawLinearProbingHashMap withTableCapacity(int tableCapacity, int maxInactiveDataCount,
                                                            HashCodeComputer hashCodeComputer, int maxLoadFactorPercent,
                                                            int maxKeyLength) {
        return new RawLinearProbingHashMap(hashCodeComputer, tableCapacity, maxInactiveDataCount, maxLoadFactorPercent,
                maxKeyLength);
    }

    protected RawLinearProbingHashMap(HashCodeComputer hashCodeComputer, int tableCapacity, int maxInactiveDataCount,
                                      int loadFactor, int maxKeyLength) {
        if (tableCapacity < MIN_CAPACITY || Integer.bitCount(tableCapacity) != 1)
            throw new IllegalArgumentException("tableCapacity must be a power of 2 and >= " + MIN_CAPACITY + ": " + tableCapacity);
        if (loadFactor <= 0 || loadFactor >= 100)
            throw new IllegalArgumentException("loadFactor must be in (0, 100): " + loadFactor);
        if (maxKeyLength <= 0 || maxKeyLength > CACHE_LINE * 16)
            throw new IllegalArgumentException("maxKeyLength must be in (0, " + CACHE_LINE * 16 + "]: " + maxKeyLength);

        this.hashCodeComputer = hashCodeComputer;
        this.loadFactor = loadFactor;
        this.maxKeyLength = maxKeyLength;
        this.blockShift = 32 - Integer.numberOfLeadingZeros(maxKeyLength + HEADER - 1); // ceil(log2(maxKeyLength + 8))
        this.inactiveDataQueue = new FixedSizeQueue<>(maxInactiveDataCount);
        allocTable(tableCapacity);
        CLEANER.register(this, memory);
    }

    private void allocTable(int cap) {
        final long bytes = (long) cap << blockShift;
        final long address = UNSAFE.allocateMemory(bytes + CACHE_LINE);
        UNSAFE.setMemory(address, bytes + CACHE_LINE, (byte) 0);
        memory.address = address;
        base = (address + CACHE_LINE - 1) & -CACHE_LINE;
        entries = new DataPayload[cap];
        lengthMask = cap - 1;
        threshold = Math.max(1, Math.min(cap - 1, (int) ((long) cap * loadFactor / 100)));
    }

    private long block(int idx) {
        return base + ((long) idx << blockShift);
    }

    /** {@code hash} in the low half, {@code len} in the high half: the header as one {@code getLong} reads it. */
    private static long header(int hash, int len) {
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

    private boolean isEmpty(int idx) {
        return UNSAFE.getInt(block(idx)) == 0;
    }

    private boolean keyEquals(int idx, long header, AsciiString key) {
        final long b = block(idx);
        return UNSAFE.getLong(b) == header
                && bytesEqual(key.getArray(), key.getAddress(), null, b + HEADER, key.getLength());
    }

    /** @return the slot holding the key, or {@code ~slot} of the empty slot that ends its probe sequence */
    private int find(int hash, AsciiString key) {
        final long header = header(hash, key.getLength());
        for (int idx = hashIndex(hash); ; idx = (idx + 1) & lengthMask) {
            if (isEmpty(idx))
                return ~idx;
            if (keyEquals(idx, header, key))
                return idx;
        }
    }

    private void store(int idx, int hash, AsciiString key, DataPayload entry) {
        final long b = block(idx);
        UNSAFE.putLong(b, header(hash, key.getLength()));
        UNSAFE.copyMemory(key.getArray(), key.getAddress(), null, b + HEADER, key.getLength());
        entries[idx] = entry;
        entry.setInCachePosition(idx);
    }

    @Override
    public boolean putIfEmpty(DataPayload entry) {
        final AsciiString key = entry.getKey();
        if (key.getLength() > maxKeyLength)
            throw new IllegalArgumentException("Key longer than " + maxKeyLength + " bytes: " + key);
        if (count >= threshold)
            resizeTable((lengthMask + 1) * 2);

        final int hash = storedHash(key);
        final int idx = find(hash, key);
        if (idx >= 0)
            return false;

        store(~idx, hash, key, entry);
        count++;
        return true;
    }

    @Override
    public DataPayload get(AsciiString key) {
        if (key.getLength() > maxKeyLength)
            return null;
        final int idx = find(storedHash(key), key);
        return (idx < 0) ? null : entries[idx];
    }

    @Override
    public void deactivate(DataPayload entry) {
        assert get(entry.getKey()) != null;

        if (inactiveDataQueue.isFull())
            free(inactiveDataQueue.take().getInCachePosition());
        inactiveDataQueue.put(entry);
    }

    private void free(int idx) {
        final DataPayload[] es = entries;
        final long blockSize = 1L << blockShift;

        es[idx].setInCachePosition(-1);
        count--;

        int hole = idx;
        for (int cur = (idx + 1) & lengthMask; ; cur = (cur + 1) & lengthMask) {
            final int hash = UNSAFE.getInt(block(cur));
            if (hash == 0)
                break;
            final int probeDistance = (cur - hashIndex(hash)) & lengthMask;
            final int holeDistance = (cur - hole) & lengthMask;
            if (probeDistance >= holeDistance) { // the hole lies in [home, cur): the entry may move into it
                UNSAFE.copyMemory(block(cur), block(hole), blockSize);
                final DataPayload moved = es[cur];
                es[hole] = moved;
                moved.setInCachePosition(hole);
                hole = cur;
            }
        }
        UNSAFE.putLong(block(hole), 0L); // empty: only the header is read before the key bytes
        es[hole] = null;
    }

    /** Rehashes from the stored hashes: no key is read and no hash is recomputed. */
    private void resizeTable(int newCapacity) {
        final long oldAddress = memory.address;
        final long oldBase = base;
        final DataPayload[] oldEntries = entries;
        final long blockSize = 1L << blockShift;

        allocTable(newCapacity);
        for (int i = 0; i < oldEntries.length; i++) {
            final long src = oldBase + ((long) i << blockShift);
            final int hash = UNSAFE.getInt(src);
            if (hash == 0)
                continue;
            int idx = hashIndex(hash);
            while (!isEmpty(idx))
                idx = (idx + 1) & lengthMask;
            UNSAFE.copyMemory(src, block(idx), blockSize);
            entries[idx] = oldEntries[i];
            entries[idx].setInCachePosition(idx);
        }
        UNSAFE.freeMemory(oldAddress);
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
