package com.xgdt.dx12.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DebugChartMergeTest {

    private static final class EqualButDistinctPipeline {
        private final String name;

        EqualButDistinctPipeline(String name) {
            this.name = name;
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof EqualButDistinctPipeline other && this.name.equals(other.name);
        }

        @Override
        public int hashCode() {
            return this.name.hashCode();
        }
    }

    @Test
    void compatibilityUsesPipelineIdentityAndValueEqualityForTextureAndScissor() {
        EqualButDistinctPipeline pipeA = new EqualButDistinctPipeline("gui");
        EqualButDistinctPipeline pipeB = new EqualButDistinctPipeline("gui");
        String texA = new String("tex");
        String texB = new String("tex");
        DebugChartMerge.Bounds scissorA = new DebugChartMerge.Bounds(0, 0, 100, 60);
        DebugChartMerge.Bounds scissorB = new DebugChartMerge.Bounds(0, 0, 100, 60);

        assertTrue(DebugChartMerge.isCompatible(pipeA, texA, scissorA, pipeA, texB, scissorB));
        assertFalse(DebugChartMerge.isCompatible(pipeA, texA, scissorA, pipeB, texB, scissorB));
        assertFalse(DebugChartMerge.isCompatible(pipeA, texA, scissorA, pipeA, "other", scissorB));
        assertFalse(
                DebugChartMerge.isCompatible(
                        pipeA, texA, scissorA, pipeA, texB, new DebugChartMerge.Bounds(1, 0, 100, 60)));
        assertTrue(DebugChartMerge.isCompatible(pipeA, null, null, pipeA, null, null));
        assertFalse(DebugChartMerge.isCompatible(pipeA, texA, null, pipeA, null, null));
    }

    @Test
    void unionBoundsExpandsAcrossConsecutiveBars() {
        DebugChartMerge.Batch<String> batch = new DebugChartMerge.Batch<>();
        Object pipe = new Object();

        assertTrue(batch.isEmpty());
        assertNull(batch.unionBounds());

        assertTrue(batch.offer("bar1", pipe, "tex", null, 10, 40, 11, 60));
        assertTrue(batch.offer("bar2", pipe, "tex", null, 11, 25, 12, 60));
        assertTrue(batch.offer("bar3", pipe, "tex", null, 12, 50, 13, 62));

        assertEquals(3, batch.size());
        DebugChartMerge.Bounds union = batch.unionBounds();
        assertNotNull(union);
        assertEquals(10, union.left());
        assertEquals(25, union.top());
        assertEquals(13, union.right());
        assertEquals(62, union.bottom());
        assertEquals(3, union.width());
        assertEquals(37, union.height());
    }

    @Test
    void flushOnMismatchEmitsPreviousBatchAndStartsNewOne() {
        DebugChartMerge.Batch<String> batch = new DebugChartMerge.Batch<>();
        Object pipe1 = new Object();
        Object pipe2 = new Object();
        List<List<String>> flushed = new ArrayList<>();

        assertTrue(batch.offer("a", pipe1, "tex", null, 0, 10, 1, 20));
        assertTrue(batch.offer("b", pipe1, "tex", null, 1, 5, 2, 20));

        // Pipeline identity mismatch
        assertFalse(batch.offer("c", pipe2, "tex", null, 2, 0, 3, 20));
        DebugChartMerge.Bounds firstBounds = batch.flush(flushed::add);
        assertEquals(new DebugChartMerge.Bounds(0, 5, 2, 20), firstBounds);
        assertTrue(batch.isEmpty());

        assertTrue(batch.offer("c", pipe2, "tex", null, 2, 0, 3, 20));

        // Scissor mismatch
        assertFalse(batch.offer("d", pipe2, "tex", new DebugChartMerge.Bounds(0, 0, 50, 50), 3, 0, 4, 20));
        DebugChartMerge.Bounds secondBounds = batch.flush(flushed::add);
        assertEquals(new DebugChartMerge.Bounds(2, 0, 3, 20), secondBounds);
        assertTrue(batch.isEmpty());

        assertEquals(List.of(List.of("a", "b"), List.of("c")), flushed);
    }

    @Test
    void clearResetsBatchAndBounds() {
        DebugChartMerge.Batch<String> batch = new DebugChartMerge.Batch<>();
        Object pipe = new Object();

        assertTrue(batch.offer("x", pipe, "tex", null, 5, 5, 10, 10));
        assertEquals(1, batch.size());
        assertNotNull(batch.unionBounds());

        batch.clear();
        assertTrue(batch.isEmpty());
        assertEquals(0, batch.size());
        assertNull(batch.unionBounds());
        assertNull(batch.pipeline());
        assertNull(batch.textureSetup());
        assertNull(batch.scissorArea());

        // After reset, a different pipeline can be accepted cleanly.
        Object otherPipe = new Object();
        assertTrue(batch.offer("y", otherPipe, "tex2", null, 20, 30, 21, 40));
        assertEquals(new DebugChartMerge.Bounds(20, 30, 21, 40), batch.unionBounds());
    }
}
