package maps;

import hashing.HashCodeComputer;
import internal.AsciiString;
import internal.DataPayload;
import internal.FixedSizeQueue;

import static internal.UnsafeAccess.UNSAFE;

/**
 * {@link LinearProbingHashMap} with the key's hash, length and last 4 bytes inlined in an {@code int[]} table,
 * 3 ints (12 B) per slot; slot {@code i} owns table ints {@code [3i, 3i+3)} and {@code entries[i]}:
 * <pre>
 *   [hash, len, the last 4 bytes of the key (zero-padded for shorter keys)]
 * </pre>
 * Sequential order ids differ in their last chars, so a mismatch is rejected from the table line alone. For keys of up to
 * 4 chars a match is the whole key, so the payload is not dereferenced at all; longer keys are confirmed with {@code equals}.
 * Emptiness is read from the table too ({@code hash == 0}; a stored hash is never 0), so probing touches {@code entries}
 * only on a match.
 */
public final class InlineKeyLinearProbingHashMap implements Cache {
    public static final int MIN_CAPACITY = 16;
    public static final float DEFAULT_LOAD_FACTOR = 0.5f;
    private static final int NULL = Integer.MIN_VALUE;

    private static final int STRIDE = 3;
    private static final int HASH = 0;
    private static final int LEN = 1;
    private static final int TAIL = 2;

    private final HashCodeComputer hashCodeComputer;
    private final float loadFactor;
    private final FixedSizeQueue<DataPayload> inactiveDataQueue; // contains most recent inactive orders

    private int count = 0;

    private int[] table;            // [hash, len, tail] per slot
    private DataPayload[] entries;  // payload per slot
    private int threshold;

    /** Legacy sizing, like {@link LinearProbingHashMap}: twice the larger of the active and inactive counts. */
    public InlineKeyLinearProbingHashMap(int activeDataCount, int maxInactiveDataCount, HashCodeComputer hashCodeComputer) {
        this(hashCodeComputer, LinearProbingHashMap.defaultTableCapacity(activeDataCount, maxInactiveDataCount),
                maxInactiveDataCount, DEFAULT_LOAD_FACTOR);
    }

    private InlineKeyLinearProbingHashMap(HashCodeComputer hashCodeComputer, int tableCapacity, int maxInactiveDataCount,
                                          float maxLoadFactor) {
        if (tableCapacity < MIN_CAPACITY || Integer.bitCount(tableCapacity) != 1)
            throw new IllegalArgumentException("tableCapacity must be a power of 2 and >= " + MIN_CAPACITY + ": " + tableCapacity);
        if (!(maxLoadFactor > 0 && maxLoadFactor < 1))
            throw new IllegalArgumentException("maxLoadFactor must be in (0, 1): " + maxLoadFactor);

        this.loadFactor = maxLoadFactor;
        allocTable(tableCapacity);
        inactiveDataQueue = new FixedSizeQueue<>(maxInactiveDataCount);
        this.hashCodeComputer = hashCodeComputer;
    }

    /** A map with exactly {@code tableCapacity} slots, resized only when the load reaches {@code maxLoadFactor}. */
    public static InlineKeyLinearProbingHashMap withTableCapacity(int tableCapacity, int maxInactiveDataCount,
                                                                  HashCodeComputer hashCodeComputer, float maxLoadFactor) {
        return new InlineKeyLinearProbingHashMap(hashCodeComputer, tableCapacity, maxInactiveDataCount, maxLoadFactor);
    }

    private void allocTable(int cap) {
        table = new int[cap * STRIDE];
        entries = new DataPayload[cap];
        threshold = Math.max(1, Math.min(cap - 1, (int) (cap * loadFactor)));
    }

    /** Rehashes from the stored hashes: no key is read and no hash is recomputed. */
    private void resizeTable(int newSize) {
        final int curLength = entries.length;
        final int[] saveTable = table;
        final DataPayload[] saveOrders = entries;

        allocTable(newSize);
        count = 0;

        for (int i = 0; i < curLength; i++) {
            final int base = i * STRIDE;
            final int hash = saveTable[base + HASH];
            if (hash != 0)
                putEntry(saveOrders[i], hash, saveTable[base + LEN], saveTable[base + TAIL], hashIndex(hash));
        }
    }

    private boolean isFilled(int idx) {
        return table[idx * STRIDE + HASH] != 0;
    }

    private boolean isEmpty(int idx) {
        return table[idx * STRIDE + HASH] == 0;
    }

    private void store(int idx, int hash, int len, int tail, DataPayload entry) {
        final int[] t = table;
        final int base = idx * STRIDE;
        t[base + HASH] = hash;
        t[base + LEN] = len;
        t[base + TAIL] = tail;
        entries[idx] = entry;
        entry.setInCachePosition(idx);
    }

    private void clear(int idx) {
        final int[] t = table;
        final int base = idx * STRIDE;
        t[base + HASH] = 0;
        t[base + LEN] = 0;
        t[base + TAIL] = 0;
        entries[idx] = null;
    }

    private void free(int idx) {
        count--;
        entries[idx].setInCachePosition(-1);
        clear(idx);

        compactChain(idx);
    }

    private void compactChain(int deletedIdx) {
        final int[] t = table;
        int curIdx = deletedIdx;
        final int lengthMask = entries.length - 1;

        while (true) {
            curIdx = (curIdx + 1) & lengthMask;
            if (isEmpty(curIdx)) {
                break;
            }

            final int base = curIdx * STRIDE;
            final int hash = t[base + HASH];
            final int hidx = hashIndex(hash);
            if ((curIdx < hidx && (hidx <= deletedIdx || deletedIdx <= curIdx)) ||
                    (hidx <= deletedIdx && deletedIdx <= curIdx)) {
                store(deletedIdx, hash, t[base + LEN], t[base + TAIL], entries[curIdx]);
                clear(curIdx);
                deletedIdx = curIdx;
            }
        }
    }

    /** Inline check first; {@code equals} only when the key is longer than the inlined tail. */
    private boolean keyEquals(int idx, int hash, int len, int tail, AsciiString key) {
        final int[] t = table;
        final int base = idx * STRIDE;
        return t[base + HASH] == hash && t[base + LEN] == len && t[base + TAIL] == tail
                && (len <= Integer.BYTES || entries[idx].getKey().equals(key));
    }

    private int find(AsciiString key) {
        final int hash = storedHash(key);
        return find(hashIndex(hash), hash, key.getLength(), tail(key), key);
    }

    private int find(int hidx, int hash, int len, int tail, AsciiString key) {
        final int lengthMask = entries.length - 1;
        for (; isFilled(hidx); hidx = (hidx + 1) & lengthMask) {
            if (keyEquals(hidx, hash, len, tail, key)) {
                return hidx;
            }
        }
        return NULL;
    }

    /** The key's hash as stored: never 0, which marks an empty slot. */
    private int storedHash(AsciiString key) {
        final int hash = hashCodeComputer.hashCode(key);
        return (hash == 0) ? 1 : hash;
    }

    private int hashIndex(int hash) {
        return HashCodeComputer.computeModPowerOfTwoHashCode(hash, entries.length);
    }

    /** The last 4 bytes of the key; a shorter key is zero-padded (its length is stored too, so this is unambiguous). */
    private static int tail(AsciiString key) {
        final byte[] a = key.getArray();
        final int n = key.getLength();
        if (n >= Integer.BYTES)
            return UNSAFE.getInt(a, key.getAddress() + n - Integer.BYTES);
        int v = 0;
        for (int i = 0; i < n; i++)
            v |= (a[i] & 0xFF) << (8 * i);
        return v;
    }

    @Override
    public boolean putIfEmpty(DataPayload entry) {
        if (count >= threshold) {
            resizeTable(entries.length * 2);
        }

        final AsciiString key = entry.getKey();
        final int hash = storedHash(key);
        final int len = key.getLength();
        final int tail = tail(key);
        int hidx = hashIndex(hash);
        final int lengthMask = entries.length - 1;
        for (; isFilled(hidx); hidx = (hidx + 1) & lengthMask) {
            if (keyEquals(hidx, hash, len, tail, key)) {
                return false;
            }
        }

        count++;
        store(hidx, hash, len, tail, entry);
        return true;
    }

    @Override
    public DataPayload get(AsciiString key) {
        final int pos = find(key);

        return (pos == NULL) ? null : entries[pos];
    }

    private void putEntry(DataPayload entry, int hash, int len, int tail, int hidx) {
        final int lengthMask = entries.length - 1;
        while (isFilled(hidx)) {
            hidx = (hidx + 1) & lengthMask;
        }
        count++;
        store(hidx, hash, len, tail, entry);
    }

    private void displaceOldestInactiveOrderIfQueueFull() {
        if (inactiveDataQueue.isFull()) {
            final DataPayload oldestEntry = inactiveDataQueue.take();
            free(oldestEntry.getInCachePosition());
        }
    }

    @Override
    public void deactivate(DataPayload entry) {
        assert find(entry.getKey()) != NULL;

        displaceOldestInactiveOrderIfQueueFull();
        inactiveDataQueue.put(entry);
    }

    @Override
    public int capacity() {
        return entries.length;
    }

    @Override
    public int size() {
        return count;
    }
}
