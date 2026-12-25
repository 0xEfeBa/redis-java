package com.redisjava.memory;

import com.redisjava.util.MemoryConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MemoryManager — bayt bazlı bellek sayımı, büyük (huge) ayırmalar,
 * boş chunk'ların iadesi ve chunk hizalaması testleri.
 */
public class MemoryAccountingTest {

    private static final int MB = 1024 * 1024;

    private MemoryManager mm;

    @AfterEach
    public void tearDown() {
        if (mm != null) {
            mm.shutdown();
        }
    }

    @Test
    public void testUsedMemory_countsSlotSizeNotChunks() {
        mm = MemoryManager.withMaxMemory(64L * MB);

        long a = mm.alloc(42); // 64-byte slot
        assertEquals(64, mm.getUsedMemory());
        long b = mm.alloc(100); // 128-byte slot
        assertEquals(64 + 128, mm.getUsedMemory());

        mm.free(a);
        mm.free(b);
        assertEquals(0, mm.getUsedMemory());
        assertEquals(64L * MB, mm.getMaxMemory());
    }

    @Test
    public void testEverySizeClass_fitsInSmallLimit() {
        // Previously each size class took a 16 MB chunk from a 4-chunk budget,
        // so the 5th distinct size failed with OOM on an almost empty server.
        mm = MemoryManager.withMaxMemory(64L * MB);
        List<Long> addresses = new ArrayList<>();
        for (int size = MemoryConstants.MIN_SLAB_SIZE; size <= MemoryConstants.MAX_SLAB_SIZE; size *= 2) {
            addresses.add(mm.alloc(size));
        }
        addresses.add(mm.alloc(MB)); // huge

        for (long address : addresses) {
            mm.free(address);
        }
        assertEquals(0, mm.getUsedMemory());
    }

    @Test
    public void testMaxMemory_isNotEnforcedByAllocations() {
        // Like Redis, the limit is checked before a command runs, never inside it,
        // so a command can never fail half way through
        mm = MemoryManager.withMaxMemory(MB);
        for (int i = 0; i < 2048; i++) {
            mm.alloc(1024);
        }
        assertEquals(2L * MB, mm.getUsedMemory());
        assertTrue(mm.getUsedMemory() > mm.getMaxMemory());
    }

    @Test
    public void testChargeAndDischarge_countOnHeapStructures() {
        mm = MemoryManager.withMaxMemory(MB);
        mm.charge(1000);
        assertEquals(1000, mm.getUsedMemory());
        mm.discharge(400);
        assertEquals(600, mm.getUsedMemory());
    }

    @Test
    public void testHugeAllocation_readWriteAndFree() {
        mm = MemoryManager.withMaxMemory(64L * MB);
        int size = 10 * MB;

        long address = mm.alloc(size);
        assertEquals(size, mm.getUsedMemory());
        assertEquals(1, mm.getHugeAllocationCount());
        assertEquals(0, mm.getAllocatedChunkCount(), "huge values do not use chunks");

        DirectBufferUtils.putByte(address, (byte) 1);
        DirectBufferUtils.putByte(address + size - 1, (byte) 2);
        assertEquals(1, DirectBufferUtils.getByte(address));
        assertEquals(2, DirectBufferUtils.getByte(address + size - 1));

        mm.free(address);
        assertEquals(0, mm.getUsedMemory());
        assertEquals(0, mm.getHugeAllocationCount());
    }

    @Test
    public void testHugeAllocation_countsInUsedMemory() {
        mm = MemoryManager.withMaxMemory(16L * MB);
        long first = mm.alloc(10 * MB);
        long second = mm.alloc(10 * MB);
        assertEquals(20L * MB, mm.getUsedMemory());
        mm.free(first);
        mm.free(second);
        assertEquals(0, mm.getUsedMemory());
    }

    @Test
    public void testAllocationAboveMaxSize_isRejected() {
        mm = MemoryManager.withMaxMemory(1024L * MB);
        int tooLarge = (int) MemoryManager.MAX_ALLOCATION_SIZE + 1;
        assertThrows(IllegalArgumentException.class, () -> mm.alloc(tooLarge));
        assertEquals(0, mm.getUsedMemory());
    }

    @Test
    public void testHugeRealloc_copiesData() {
        mm = MemoryManager.withMaxMemory(64L * MB);
        long small = mm.alloc(100);
        DirectBufferUtils.putByte(small + 99, (byte) 7);

        long big = mm.realloc(small, 100, 2 * MB);
        assertEquals(7, DirectBufferUtils.getByte(big + 99));
        assertEquals(2 * MB, mm.getUsedMemory());
        mm.free(big);
    }

    @Test
    public void testChunks_areAlignedToChunkSize() {
        for (int i = 0; i < 4; i++) {
            Chunk chunk = new Chunk(64);
            try {
                assertEquals(0, chunk.getBaseAddress() % MemoryConstants.CHUNK_SIZE);
            } finally {
                chunk.destroy();
            }
        }
    }

    @Test
    public void testManyChunks_freeInRandomOrder_releasesEmptyChunks() {
        mm = MemoryManager.withMaxMemory(256L * MB);
        int slotsPerChunk = (MemoryConstants.CHUNK_SIZE - MemoryConstants.CHUNK_HEADER_SIZE)
                / MemoryConstants.MAX_SLAB_SIZE;
        List<Long> addresses = new ArrayList<>();
        for (int i = 0; i < slotsPerChunk * 5; i++) {
            addresses.add(mm.alloc(MemoryConstants.MAX_SLAB_SIZE));
        }
        assertEquals(5, mm.getAllocatedChunkCount());

        Collections.shuffle(addresses, new Random(7));
        for (long address : addresses) {
            mm.free(address);
        }
        assertEquals(0, mm.getUsedMemory());
        assertEquals(1, mm.getAllocatedChunkCount(), "only one spare empty chunk is kept");
    }

    @Test
    public void testReleasedChunks_canBeReusedByOtherSizeClass() {
        // Fill 64 MB with 16 KB slots, free them, then fill with 1 KB slots: the
        // emptied chunks must be released rather than kept by the 16 KB class.
        mm = MemoryManager.withMaxMemory(64L * MB);
        List<Long> big = new ArrayList<>();
        for (int i = 0; i < 64 * MB / MemoryConstants.MAX_SLAB_SIZE; i++) {
            big.add(mm.alloc(MemoryConstants.MAX_SLAB_SIZE));
        }
        for (long address : big) {
            mm.free(address);
        }
        assertEquals(1, mm.getAllocatedChunkCount(), "empty 16 KB chunks returned to the OS");

        List<Long> small = new ArrayList<>();
        for (int i = 0; i < 60 * 1024; i++) { // 60 MB of 1 KB slots
            small.add(mm.alloc(1024));
        }
        assertEquals(60L * MB, mm.getUsedMemory());
        assertTrue(mm.getAllocatedChunkCount() <= 1 + 4, "1 KB slots reuse the released memory");
        for (long address : small) {
            mm.free(address);
        }
    }

    @Test
    public void testSlabLists_survivePartialFreesAcrossChunks() {
        // Frees that move chunks between full/partial/free lists while several
        // chunks share a list (the old list check mixed these up).
        mm = MemoryManager.withMaxMemory(256L * MB);
        int slotsPerChunk = (MemoryConstants.CHUNK_SIZE - MemoryConstants.CHUNK_HEADER_SIZE)
                / MemoryConstants.MAX_SLAB_SIZE;
        List<Long> addresses = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < slotsPerChunk * 3; i++) {
                addresses.add(mm.alloc(MemoryConstants.MAX_SLAB_SIZE));
            }
            // Free every other allocation, leaving all chunks partial
            for (int i = addresses.size() - 1; i >= 0; i -= 2) {
                mm.free(addresses.remove(i));
            }
        }
        for (long address : addresses) {
            mm.free(address);
        }
        assertEquals(0, mm.getUsedMemory());
        assertTrue(mm.getAllocatedChunkCount() <= 1);
    }

    @Test
    public void testShutdown_freesHugeAllocations() {
        mm = MemoryManager.withMaxMemory(64L * MB);
        mm.alloc(5 * MB);
        mm.alloc(100);
        mm.shutdown();
        assertEquals(0, mm.getUsedMemory());
        assertEquals(0, mm.getHugeAllocationCount());
        assertEquals(0, mm.getAllocatedChunkCount());
        mm = null;
    }
}
