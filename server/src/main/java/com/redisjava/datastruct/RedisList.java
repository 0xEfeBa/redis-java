package com.redisjava.datastruct;

import com.redisjava.memory.MemoryManager;


/**
 * Redis LIST data structure.
 * <p>
 * Backed by a growable circular buffer, so both ends and indexes are O(1).
 * Stores raw {@code byte[]} elements — on-heap for simplicity; the
 * Ticketmaster waiting-room typically holds at most a few thousand
 * queue entries so off-heap allocation is not required here.
 * </p>
 *
 * <h3>Supported operations</h3>
 * <ul>
 *   <li>LPUSH  – push one element to the head, O(1)</li>
 *   <li>RPUSH  – push one element to the tail, O(1)</li>
 *   <li>LPOP   – pop from the head, O(1)</li>
 *   <li>RPOP   – pop from the tail, O(1)</li>
 *   <li>LLEN   – list length, O(1)</li>
 *   <li>LRANGE – range slice [start, stop] with negative-index support, O(N)</li>
 * </ul>
 */
public class RedisList {

    /** Circular buffer: element i lives at buf[(head + i) & (buf.length - 1)]. */
    private byte[][] buf = new byte[8][];
    private int head;
    private int size;

    private static final int ELEMENT_OVERHEAD = 32;

    // ── Memory accounting ─────────────────────────────────────────────────

    private final MemoryManager memory;
    private long chargedBytes;

    private void account(long delta) {
        if (memory != null) {
            memory.charge(delta);
            chargedBytes += delta;
        }
    }

    public void releaseMemory() {
        if (memory != null && chargedBytes != 0) {
            memory.discharge(chargedBytes);
            chargedBytes = 0;
        }
    }

    public long getChargedBytes() {
        return chargedBytes;
    }

    public RedisList() {
        this(null);
    }

    public RedisList(MemoryManager memory) {
        this.memory = memory;
    }

    private static long cost(byte[] value) {
        return value.length + ELEMENT_OVERHEAD;
    }

    private int slot(int i) {
        return (head + i) & (buf.length - 1);
    }

    private void growIfFull() {
        if (size < buf.length) return;
        byte[][] bigger = new byte[buf.length * 2][];
        for (int i = 0; i < size; i++) bigger[i] = buf[slot(i)];
        buf = bigger;
        head = 0;
    }

    /** Converts a Redis index (negative counts from the tail) to 0..size-1, or -1. */
    private int normalize(long index) {
        long i = index < 0 ? size + index : index;
        return (i < 0 || i >= size) ? -1 : (int) i;
    }

    // ── Mutators ─────────────────────────────────────────────────────────

    public long lpush(byte[] value) {
        growIfFull();
        head = (head - 1) & (buf.length - 1);
        buf[head] = value;
        size++;
        account(cost(value));
        return size;
    }

    public long rpush(byte[] value) {
        growIfFull();
        buf[slot(size)] = value;
        size++;
        account(cost(value));
        return size;
    }

    public byte[] lpop() {
        if (size == 0) return null;
        byte[] value = buf[head];
        buf[head] = null;
        head = (head + 1) & (buf.length - 1);
        size--;
        account(-cost(value));
        return value;
    }

    public byte[] rpop() {
        if (size == 0) return null;
        int s = slot(size - 1);
        byte[] value = buf[s];
        buf[s] = null;
        size--;
        account(-cost(value));
        return value;
    }

    /**
     * Replaces the element at an index.
     *
     * @return false if the index is out of range.
     */
    public boolean set(long index, byte[] value) {
        int i = normalize(index);
        if (i < 0) return false;
        int s = slot(i);
        account(cost(value) - cost(buf[s]));
        buf[s] = value;
        return true;
    }

    /**
     * Removes elements equal to {@code value}, like LREM: count &gt; 0 from the
     * head, count &lt; 0 from the tail, 0 all of them.
     *
     * @return Number of removed elements.
     */
    public long remove(long count, byte[] value) {
        long limit = count == 0 ? Long.MAX_VALUE : Math.abs(count);
        boolean[] drop = new boolean[size];
        long removed = 0;
        if (count >= 0) {
            for (int i = 0; i < size && removed < limit; i++) {
                if (java.util.Arrays.equals(buf[slot(i)], value)) { drop[i] = true; removed++; }
            }
        } else {
            for (int i = size - 1; i >= 0 && removed < limit; i--) {
                if (java.util.Arrays.equals(buf[slot(i)], value)) { drop[i] = true; removed++; }
            }
        }
        if (removed > 0) {
            compact(drop);
        }
        return removed;
    }

    /** Keeps only the elements from start to stop (inclusive), like LTRIM. */
    public void trim(long start, long stop) {
        long s = start < 0 ? Math.max(0, size + start) : start;
        long e = stop < 0 ? size + stop : Math.min(stop, size - 1L);
        boolean[] drop = new boolean[size];
        for (int i = 0; i < size; i++) {
            drop[i] = s > e || i < s || i > e;
        }
        compact(drop);
    }

    private void compact(boolean[] drop) {
        byte[][] kept = new byte[Math.max(8, Integer.highestOneBit(Math.max(1, size)) * 2)][];
        int n = 0;
        for (int i = 0; i < size; i++) {
            byte[] v = buf[slot(i)];
            if (drop[i]) {
                account(-cost(v));
            } else {
                kept[n++] = v;
            }
        }
        buf = kept;
        head = 0;
        size = n;
    }

    // ── Accessors ─────────────────────────────────────────────────────────

    public long llen() {
        return size;
    }

    /** @return The element at an index, or null if out of range. */
    public byte[] index(long index) {
        int i = normalize(index);
        return i < 0 ? null : buf[slot(i)];
    }

    public byte[][] lrange(long start, long stop) {
        if (size == 0) {
            return new byte[0][];
        }

        // Normalize negative indices
        long s = start < 0 ? Math.max(0, size + start) : start;
        long e = stop  < 0 ? size + stop                 : stop;

        // Clamp to valid range
        if (s >= size || e < 0 || s > e) {
            return new byte[0][];
        }
        e = Math.min(e, size - 1);

        int count = (int) (e - s + 1);
        byte[][] result = new byte[count][];
        for (int k = 0; k < count; k++) {
            result[k] = buf[slot((int) s + k)];
        }
        return result;
    }

    public boolean isEmpty() {
        return size == 0;
    }
}
