package com.redisjava.memory;

import com.redisjava.util.MemoryConstants;
import static com.redisjava.util.MemoryConstants.*;

/**
 * Represents a large block of Off-Heap Memory (16MB).
 * <p>
 * A Chunk divides itself into equal-sized slots (e.g., 64 bytes) and tracks
 * usage
 * using a bitmap.
 * </p>
 * <p>
 * <b>WARNING:</b> {@value MemoryConstants#THREAD_SAFETY_WARNING}
 * </p>
 */
public class Chunk {

    private final long rawAddress;
    private final long baseAddress;
    private final long dataStartAddress;
    private final int slotSize;
    private final int maxSlots;

    private final long[] bitmap;
    private final int bitmapLength;
    private int freeCount;
    private int searchWordIndex = 0;
    /** Bit w is set when bitmap[w] has no free slot, so full words are skipped 64 at a time. */
    private final long[] fullWords;

    // Package-private for visibility from SlabCache, but accessed via
    // getters/setters now
    private Chunk prev;
    private Chunk next;

    /** The SlabCache list this chunk is currently linked into, or null. */
    Object listOwner;

    private int chunkId = -1;

    /**
     * Creates a new Chunk initialized for a specific slot size.
     *
     * @param slotSize The size of each object slot in this chunk.
     */
    public Chunk(int slotSize) {

        int dataSize = CHUNK_SIZE - CHUNK_HEADER_SIZE;

        if (dataSize % slotSize != 0) {
            dataSize = (dataSize / slotSize) * slotSize;
        }

        this.slotSize = slotSize;
        this.maxSlots = dataSize / slotSize;
        this.freeCount = maxSlots;

        // BITS_PER_LONG for 64, DIV_64_SHIFT for division optimization
        this.bitmapLength = (maxSlots + (BITS_PER_LONG - 1)) >> DIV_64_SHIFT;
        this.bitmap = new long[bitmapLength];
        this.fullWords = new long[(bitmapLength + 63) >> 6];
        // Slots past maxSlots do not exist: mark them used so they are never handed out
        int tail = maxSlots & MOD_64_MASK;
        if (tail != 0) {
            bitmap[bitmapLength - 1] = ALL_ONES << tail;
        }
        // Summary bits past the last bitmap word count as full
        int summaryTail = bitmapLength & 63;
        if (summaryTail != 0) {
            fullWords[fullWords.length - 1] = ALL_ONES << summaryTail;
        }

        // Align the chunk to CHUNK_SIZE so it covers exactly one PageMap page and no
        // two chunks share a page. The unused head and tail of the reservation are
        // never touched, so the OS does not back them with physical memory.
        this.rawAddress = DirectBufferUtils.allocate(2L * CHUNK_SIZE);
        this.baseAddress = (rawAddress + CHUNK_SIZE - 1) & -(long) CHUNK_SIZE;
        this.dataStartAddress = baseAddress + CHUNK_HEADER_SIZE;

        DirectBufferUtils.putLong(baseAddress, UNALLOCATED);
    }

    public void setChunkId(int id) {
        this.chunkId = id;
        DirectBufferUtils.putLong(baseAddress, id);
    }

    public int getChunkId() {
        return chunkId;
    }

    /**
     * 
     * Allocates a slot within this chunk.
     * 
     * @return The absolute address of the allocated slot, or -1 if full.
     */
    public long alloc() {
        if (freeCount == 0) {
            return -1;
        }

        int wordIndex = searchWordIndex;
        if (bitmap[wordIndex] == ALL_ONES) {
            wordIndex = findNonFullWord(wordIndex);
        }

        long word = bitmap[wordIndex];
        int bitIndex = Long.numberOfTrailingZeros(~word);
        int slotIndex = (wordIndex << DIV_64_SHIFT) + bitIndex;
        word |= 1L << bitIndex;
        bitmap[wordIndex] = word;
        if (word == ALL_ONES) {
            fullWords[wordIndex >> 6] |= 1L << (wordIndex & 63);
        }
        freeCount--;
        searchWordIndex = wordIndex;
        return dataStartAddress + ((long) slotIndex * slotSize);
    }

    /** Finds a bitmap word with a free slot, starting at {@code from} and wrapping. */
    private int findNonFullWord(int from) {
        int n = fullWords.length;
        int start = from >> 6;
        for (int k = 0; k <= n; k++) {
            int i = (start + k) % n;
            long summary = fullWords[i];
            if (summary != ALL_ONES) {
                return (i << 6) + Long.numberOfTrailingZeros(~summary);
            }
        }
        throw new IllegalStateException("freeCount says free slots exist, bitmap has none");
    }

    /**
     * Frees a slot at the given address.
     * 
     * @param address Absolute memory address.
     * @return true if successful, false if address is out of bounds.
     */
    public boolean free(long address) {

        if (address < dataStartAddress || address >= dataStartAddress + ((long) maxSlots * slotSize)) {
            return false;
        }

        long offset = address - dataStartAddress;

        if (offset % slotSize != 0) {
            throw new IllegalArgumentException("Address " + address + " is not aligned to slot size " + slotSize);
        }

        int slotIndex = (int) (offset / slotSize);
        // slotIndex / 64 -> slotIndex >> 6
        int wordIndex = slotIndex >> DIV_64_SHIFT;
        // slotIndex % 64 -> slotIndex & 63
        int bitIndex = slotIndex & MOD_64_MASK;

        long mask = 1L << bitIndex;
        long word = bitmap[wordIndex];

        if ((word & mask) == 0) {
            throw new IllegalStateException(
                    "Double-free detected at address: " + address + " (slot: " + slotIndex + ")");
        }

        if (word == ALL_ONES) {
            fullWords[wordIndex >> 6] &= ~(1L << (wordIndex & 63));
        }
        bitmap[wordIndex] = word & ~mask;
        freeCount++;

        searchWordIndex = wordIndex;

        return true;
    }

    public boolean containsAddress(long address) {
        return address >= baseAddress && address < baseAddress + CHUNK_SIZE;
    }

    public boolean isFull() {
        return freeCount == 0;
    }

    public boolean isEmpty() {
        return freeCount == maxSlots;
    }

    public int getFreeCount() {
        return freeCount;
    }

    public void destroy() {
        DirectBufferUtils.free(rawAddress);
    }

    public long getBaseAddress() {
        return baseAddress;
    }

    public int getSlotSize() {

        return slotSize;

    }

    // Encapsulation Methods for Linked List
    public Chunk getPrev() {
        return prev;
    }

    public void setPrev(Chunk prev) {
        this.prev = prev;
    }

    public Chunk getNext() {
        return next;
    }

    public void setNext(Chunk next) {
        this.next = next;
    }
}
