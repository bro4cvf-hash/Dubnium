package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class BufferGrowthAndBatchTest {
    private record Entry(String id, boolean opaque, int pipelineKey) {
    }

    @Test
    void bufferGrowthUsesVanillaWhenLargerThanHalfCapacity() {
        assertEquals(1024L, BufferGrowth.growth(512L, 1024L));
        assertEquals(2048L, BufferGrowth.growth(2048L, 2048L));
    }

    @Test
    void bufferGrowthUsesGeometricHalfCapacityWhenLargerThanVanilla() {
        long vanillaCap = 2_097_152L;
        assertEquals(5_000_000L, BufferGrowth.growth(10_000_000L, vanillaCap));
        assertEquals(32_000_000L, BufferGrowth.growth(64_000_000L, vanillaCap));
    }

    @Test
    void bufferGrowthClampsToPreventSignedIntOverflow() {
        long capacity = Integer.MAX_VALUE - 100L;
        assertEquals(100L, BufferGrowth.growth(capacity, 2_097_152L));
        assertEquals(Integer.MAX_VALUE, capacity + BufferGrowth.growth(capacity, 2_097_152L));

        assertEquals(0L, BufferGrowth.growth(Integer.MAX_VALUE, 2_097_152L));
        assertEquals(0L, BufferGrowth.growth((long) Integer.MAX_VALUE + 4096L, 2_097_152L));
    }

    @Test
    void bufferGrowthHandlesZeroAndNegativeInputs() {
        assertEquals(1024L, BufferGrowth.growth(0L, 1024L));
        assertEquals(512L, BufferGrowth.growth(-10L, 512L));
        assertEquals(0L, BufferGrowth.growth(0L, -16L));
    }

    @Test
    void batchOrderSortsOpaqueRunsAndPreservesTranslucentBarriers() {
        List<Entry> entries = new ArrayList<>(List.of(
            new Entry("a1", true, 30),
            new Entry("a2", true, 10),
            new Entry("a3", true, 20),
            new Entry("t1", false, 99),
            new Entry("b1", true, 50),
            new Entry("b2", true, 40),
            new Entry("b3", true, 40),
            new Entry("t2", false, 1),
            new Entry("c1", true, 5),
            new Entry("c2", true, 2)
        ));

        BatchOrder.sortOpaqueRuns(entries, Entry::opaque, Entry::pipelineKey);

        List<String> ids = entries.stream().map(Entry::id).toList();
        assertEquals(
            List.of("a2", "a3", "a1", "t1", "b2", "b3", "b1", "t2", "c2", "c1"),
            ids
        );
    }

    @Test
    void batchOrderParallelSortsSmallAndLargeRunsInLockstep() {
        // Small run (<= 16, insertion sort path)
        List<Entry> smallKeys = new ArrayList<>(List.of(
            new Entry("o1", true, 3),
            new Entry("o2", true, 1),
            new Entry("o3", true, 2),
            new Entry("t", false, 0),
            new Entry("o4", true, 9),
            new Entry("o5", true, 4)
        ));
        List<String> smallVals = new ArrayList<>(List.of("v1", "v2", "v3", "vt", "v4", "v5"));

        BatchOrder.sortOpaqueRunsParallel(smallKeys, smallVals, Entry::opaque, Entry::pipelineKey);

        assertEquals(List.of("v2", "v3", "v1", "vt", "v5", "v4"), smallVals);
        assertEquals(List.of("o2", "o3", "o1", "t", "o5", "o4"),
            smallKeys.stream().map(Entry::id).toList());

        // Large run (> 16, TimSort path)
        List<Entry> largeKeys = new ArrayList<>();
        List<Integer> largeVals = new ArrayList<>();
        for (int i = 24; i >= 0; i--) {
            largeKeys.add(new Entry("k" + i, true, i));
            largeVals.add(i);
        }
        largeKeys.add(new Entry("barrier", false, -100));
        largeVals.add(-100);
        largeKeys.add(new Entry("after2", true, 8));
        largeVals.add(8);
        largeKeys.add(new Entry("after1", true, 3));
        largeVals.add(3);

        BatchOrder.sortOpaqueRunsParallel(largeKeys, largeVals, Entry::opaque, Entry::pipelineKey);

        for (int i = 0; i <= 24; i++) {
            assertEquals(i, largeKeys.get(i).pipelineKey());
            assertEquals(i, largeVals.get(i));
        }
        assertEquals("barrier", largeKeys.get(25).id());
        assertEquals(-100, largeVals.get(25));
        assertEquals(3, largeVals.get(26));
        assertEquals(8, largeVals.get(27));
        assertTrue(largeKeys.size() == largeVals.size());
    }
}
