package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

class BackgroundVertexCopyTest {

    @Test
    void splitsLargeRangesIntoFixedChunksAndGrowsDynamically() {
        AtomicInteger chunksSeen = new AtomicInteger();
        BackgroundVertexCopy copy = new BackgroundVertexCopy((src, dst, size) -> {
            assertTrue(size > 0 && size <= BackgroundVertexCopy.CHUNK_BYTES);
            chunksSeen.incrementAndGet();
        });

        // 20 chunks * 32 KiB + 123 bytes -> 21 chunks (exceeds initial capacity of 16)
        long total = 20L * BackgroundVertexCopy.CHUNK_BYTES + 123L;
        copy.add(0x1000L, 0x2000L, total);
        assertEquals(21, copy.chunkCount());

        // Low EMA (0) skips waking worker and drains inline.
        assertFalse(copy.dispatch());
        assertFalse(copy.hasStartedWorker());
        copy.finish();

        assertEquals(21, chunksSeen.get());
        assertEquals(0, copy.chunkCount());
        assertEquals(BackgroundVertexCopy.IDLE, copy.state());
    }

    @Test
    void skipsWakeWhenEmaBelow250MicrosAndWakesWhenAbove() {
        BackgroundVertexCopy copy = new BackgroundVertexCopy((src, dst, size) -> {});
        try {
            // Below 250 us -> shouldSkipWake() stays true.
            for (int i = 0; i < 64; i++) {
                copy.recordFrameNanos(100_000L);
            }
            assertTrue(copy.averageFrameNanos() < BackgroundVertexCopy.SKIP_WAKE_THRESHOLD_NANOS);
            assertTrue(copy.shouldSkipWake());

            copy.add(100L, 200L, 64L);
            assertFalse(copy.dispatch());
            assertFalse(copy.lastDispatchWokeWorker());
            assertFalse(copy.hasStartedWorker());
            copy.finish();

            // Drive EMA above 250 us -> should wake lazy daemon worker.
            for (int i = 0; i < 64; i++) {
                copy.recordFrameNanos(1_000_000L);
            }
            assertTrue(copy.averageFrameNanos() >= BackgroundVertexCopy.SKIP_WAKE_THRESHOLD_NANOS);
            assertFalse(copy.shouldSkipWake());

            copy.add(100L, 200L, 64L);
            assertTrue(copy.dispatch());
            assertTrue(copy.lastDispatchWokeWorker());
            assertTrue(copy.hasStartedWorker());
            copy.finish();
            assertEquals(BackgroundVertexCopy.IDLE, copy.state());
        } finally {
            copy.shutdown();
        }
    }

    @Test
    void parallelCopyMatchesSourceByteForByte() {
        int size = 512 * 1024 + 37;
        byte[] expected = new byte[size];
        for (int i = 0; i < size; i++) {
            expected[i] = (byte) (i * 31 + 17);
        }
        ByteBuffer src = MemoryUtil.memAlloc(size);
        ByteBuffer dst = MemoryUtil.memAlloc(size);
        BackgroundVertexCopy copy = new BackgroundVertexCopy();
        try {
            src.put(0, expected);
            src.position(0).limit(size);
            dst.position(0).limit(size);

            for (int i = 0; i < 64; i++) {
                copy.recordFrameNanos(2_000_000L);
            }
            copy.copyBytes(src, dst);

            byte[] actual = new byte[size];
            dst.get(0, actual);
            assertArrayEquals(expected, actual);
            assertEquals(size, src.position());
            assertEquals(size, dst.position());
        } finally {
            copy.shutdown();
            MemoryUtil.memFree(src);
            MemoryUtil.memFree(dst);
        }
    }

    @Test
    void inlineDrainWorksWithHeapBuffers() {
        int size = 4096;
        byte[] expected = new byte[size];
        for (int i = 0; i < size; i++) {
            expected[i] = (byte) (i ^ 0x5A);
        }
        ByteBuffer src = ByteBuffer.wrap(expected);
        ByteBuffer dst = ByteBuffer.allocate(size);
        BackgroundVertexCopy copy = new BackgroundVertexCopy();
        copy.copyBytes(src, dst);
        assertArrayEquals(expected, dst.array());
        assertEquals(size, src.position());
        assertEquals(size, dst.position());
    }
}
