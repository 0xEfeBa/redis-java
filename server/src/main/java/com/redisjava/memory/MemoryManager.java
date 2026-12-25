package com.redisjava.memory;

import com.redisjava.util.MemoryConstants;

import java.util.HashMap;
import java.util.Map;

import static com.redisjava.util.MemoryConstants.*;

/**
 * Main entry point for Off-Heap Memory Management.
 * <p>
 * Allocations up to {@value MemoryConstants#MAX_SLAB_SIZE} bytes come from
 * size-class slabs carved out of 16 MB chunks. Larger allocations ("huge",
 * up to {@link #MAX_ALLOCATION_SIZE}) are taken directly from the OS.
 * </p>
 * <p>
 * Used memory is the number of bytes handed out (slab slot sizes plus huge
 * allocation sizes, plus on-heap data structures {@link #charge charged} to
 * it), the same way Redis reports {@code used_memory}. Chunks that become
 * empty are returned to the OS, keeping at most one spare per size class.
 * </p>
 * <p>
 * Like Redis, the {@code maxmemory} limit is not enforced here: allocations
 * never fail because of it, so a command can never be cut off half way.
 * Write commands are checked against the limit before they run
 * ({@link EvictionManager#ensureMemory()}), which evicts keys or rejects
 * the command with an OOM error.
 * </p>
 * <p>
 * <b>WARNING:</b> {@value MemoryConstants#THREAD_SAFETY_WARNING}
 * </p>
 */
public class MemoryManager {

    /** Largest single allocation, matching Redis's default {@code proto-max-bulk-len}. */
    public static final long MAX_ALLOCATION_SIZE = 512L * 1024 * 1024;

    private final SlabCache[] slabs;
    private Chunk[] chunksById = new Chunk[16];
    private int[] freeIds = new int[16];
    private final PageMap pageMap;
    private final Map<Long, Long> hugeAllocations = new HashMap<>();

    private final long maxMemory;

    private int freeIdCount = 0;
    private int nextId = 0;
    private int chunkCount = 0;
    private long usedBytes = 0;
    private boolean isShutdown = false;

    /**
     * Creates a MemoryManager with default settings (Max 16GB).
     */
    public MemoryManager() {
        this(DEFAULT_MAX_CHUNKS);
    }

    /**
     * Creates a MemoryManager whose {@code maxmemory} is {@code maxChunks} × 16 MB.
     *
     * @param maxChunks Memory limit expressed in 16MB chunks.
     */
    public MemoryManager(int maxChunks) {
        this(chunksToBytes(maxChunks), true);
    }

    /**
     * Creates a MemoryManager with a {@code maxmemory} limit in bytes, used by eviction.
     *
     * @param maxMemoryBytes The {@code maxmemory} limit.
     * @return A new memory manager.
     */
    public static MemoryManager withMaxMemory(long maxMemoryBytes) {
        if (maxMemoryBytes <= 0) {
            throw new IllegalArgumentException("Max memory must be positive");
        }
        return new MemoryManager(maxMemoryBytes, true);
    }

    private static long chunksToBytes(int maxChunks) {
        if (maxChunks <= 0) {
            throw new IllegalArgumentException("Max chunks must be positive");
        }
        return (long) maxChunks * CHUNK_SIZE;
    }

    private MemoryManager(long maxMemory, boolean validated) {
        this.maxMemory = maxMemory;
        this.pageMap = new PageMap();

        int classCount = 0;
        for (int s = MIN_SLAB_SIZE; s <= MAX_SLAB_SIZE; s *= 2) {
            classCount++;
        }

        slabs = new SlabCache[classCount];
        int index = 0;
        for (int s = MIN_SLAB_SIZE; s <= MAX_SLAB_SIZE; s *= 2) {
            slabs[index++] = new SlabCache(s, this);
        }

    }

    /**
     * Allocates off-heap memory of the requested size.
     *
     * @param size Size in bytes. Small sizes are rounded up to the nearest slab size.
     * @return The 64-bit absolute memory address.
     * @throws IllegalArgumentException if size is not positive or above {@link #MAX_ALLOCATION_SIZE}.
     */
    public long alloc(int size) {
        if (size <= 0)
            throw new IllegalArgumentException("Size must be positive");
        if (size > MAX_SLAB_SIZE)
            return allocHuge(size);

        SlabCache slab = getSlabCache(size);
        int slotSize = slab.getObjectSize();
        long address = slab.alloc();
        usedBytes += slotSize;
        return address;
    }

    private long allocHuge(int size) {
        if (size > MAX_ALLOCATION_SIZE) {
            throw new IllegalArgumentException(
                    "Allocation of " + size + " bytes exceeds the " + MAX_ALLOCATION_SIZE + " byte limit");
        }
        long address = DirectBufferUtils.allocate(size);
        hugeAllocations.put(address, (long) size);
        usedBytes += size;
        return address;
    }

    /**
     * Adds bytes held by on-heap data structures (lists, sorted sets) to used
     * memory, so {@code maxmemory} and eviction account for them.
     *
     * @param bytes Estimated size in bytes.
     */
    public void charge(long bytes) {
        usedBytes += bytes;
    }

    /**
     * Removes bytes previously added with {@link #charge(long)}.
     *
     * @param bytes Estimated size in bytes.
     */
    public void discharge(long bytes) {
        usedBytes -= bytes;
    }

    /**
     * Frees the memory at the given address.
     *
     * @param address The absolute memory address returned by alloc().
     * @throws IllegalArgumentException if the address is invalid or unknown.
     */
    public void free(long address) {
        int chunkId = pageMap.get(address);

        if (chunkId == PageMap.NOT_FOUND) {
            // Chunks own every page they cover, so an unmapped address can only be huge
            Long size = hugeAllocations.remove(address);
            if (size == null) {
                throw new IllegalArgumentException(
                        String.format("Unknown memory address (PageMap miss): %d (0x%X), Page: %d",
                                address, address, address >>> MemoryConstants.PAGE_SHIFT));
            }
            DirectBufferUtils.free(address);
            usedBytes -= size;
            return;
        }
        if (chunkId >= chunksById.length) {
            throw new IllegalArgumentException(String.format("Invalid chunkId: %d for address: %d",
                    chunkId, address));
        }

        Chunk targetChunk = chunksById[chunkId];

        if (targetChunk == null) {
            throw new IllegalArgumentException("Chunk is null for id: " + chunkId);
        }

        if (!targetChunk.containsAddress(address)) {
            throw new IllegalArgumentException(String.format("Chunk %d [0x%X - 0x%X] does not contain address 0x%X",
                    chunkId, targetChunk.getBaseAddress(), targetChunk.getBaseAddress() + MemoryConstants.CHUNK_SIZE,
                    address));
        }

        boolean success = targetChunk.free(address);
        if (!success) {
            throw new RuntimeException("Failed to free address " + address);
        }

        int slotSize = targetChunk.getSlotSize();
        usedBytes -= slotSize;
        getSlabCache(slotSize).notifyFree(targetChunk);
    }

    /**
     * Reallocates a block to a new size.
     *
     * @param address The existing memory address.
     * @param oldSize The current size in bytes.
     * @param newSize The requested new size in bytes.
     * @return The new memory address.
     */
    public long realloc(long address, int oldSize, int newSize) {
        if (address == 0) {
            throw new IllegalArgumentException("Address must be valid");
        }
        if (oldSize <= 0 || newSize <= 0) {
            throw new IllegalArgumentException("Sizes must be positive");
        }
        if (oldSize == newSize) {
            return address;
        }

        long newAddress = alloc(newSize);
        long bytesToCopy = Math.min(oldSize, newSize);
        DirectBufferUtils.copyMemory(address, newAddress, bytesToCopy);
        free(address);
        return newAddress;
    }

    /**
     * Registers a new chunk with the manager.
     * Internal use only (called by SlabCache).
     *
     * @param chunk The new chunk to register.
     */
    public void registerChunk(Chunk chunk) {
        int id;
        if (freeIdCount > 0) {
            id = freeIds[--freeIdCount];
        } else {
            id = nextId++;
            if (id >= chunksById.length) {
                chunksById = java.util.Arrays.copyOf(chunksById, chunksById.length * 2);
                freeIds = java.util.Arrays.copyOf(freeIds, freeIds.length * 2);
            }
        }
        chunk.setChunkId(id);
        chunksById[id] = chunk;
        chunkCount++;

        pageMap.put(chunk.getBaseAddress(), CHUNK_SIZE, id);
    }

    /**
     * Unregisters an empty chunk and returns its memory to the OS.
     * Internal use only (called by SlabCache).
     *
     * @param chunk An empty chunk that is in no slab list.
     */
    void releaseChunk(Chunk chunk) {
        int id = chunk.getChunkId();
        pageMap.remove(chunk.getBaseAddress(), CHUNK_SIZE);
        chunksById[id] = null;
        freeIds[freeIdCount++] = id;
        chunkCount--;
        chunk.destroy();
    }

    /**
     * Cleanups all off-heap memory.
     * Must be called on application shutdown to prevent memory leaks.
     */
    public void shutdown() {
        isShutdown = true;
        for (int i = 0; i < chunksById.length; i++) {
            if (chunksById[i] != null) {
                chunksById[i].destroy();
                chunksById[i] = null;
            }
        }
        for (long address : hugeAllocations.keySet()) {
            DirectBufferUtils.free(address);
        }
        hugeAllocations.clear();
        chunkCount = 0;
        nextId = 0;
        freeIdCount = 0;
        usedBytes = 0;
        pageMap.clear();
    }

    /**
     * @return true if shutdown() has been called.
     */
    public boolean isShutdown() {
        return isShutdown;
    }

    private SlabCache getSlabCache(int size) {
        int alignedSize = MIN_SLAB_SIZE;
        // Optimization: Could use bit manipulation here too, but loop is safe for now
        while (alignedSize < size) {
            alignedSize *= 2;
        }

        if (alignedSize > MAX_SLAB_SIZE) {
            throw new IllegalArgumentException("Size too large");
        }

        // Replaced magic number 5 with constant MIN_SLAB_SHIFT
        int index = Integer.numberOfTrailingZeros(alignedSize) - MIN_SLAB_SHIFT;

        if (index < 0 || index >= slabs.length) {
            return slabs[slabs.length - 1]; // Should not happen given logic above
        }
        return slabs[index];
    }

    /**
     * @return Number of 16MB chunks currently held.
     */
    public int getAllocatedChunkCount() {
        return chunkCount;
    }

    /**
     * @return Number of live allocations larger than the biggest slab.
     */
    public int getHugeAllocationCount() {
        return hugeAllocations.size();
    }

    /**
     * @return Bytes currently in use (slab slot sizes, huge allocations and charged bytes).
     */
    public long getUsedMemory() {
        return usedBytes;
    }

    /**
     * @return The memory limit ({@code maxmemory}) in bytes.
     */
    public long getMaxMemory() {
        return maxMemory;
    }

    /**
     * @return Bytes reserved from the OS by chunks and huge allocations, including
     *         free space inside chunks (comparable to Redis's {@code used_memory_rss}).
     */
    public long getReservedMemory() {
        long huge = 0;
        for (long size : hugeAllocations.values()) {
            huge += size;
        }
        return (long) chunkCount * CHUNK_SIZE + huge;
    }
}
