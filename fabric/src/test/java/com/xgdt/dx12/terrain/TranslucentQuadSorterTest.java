package com.xgdt.dx12.terrain;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TranslucentQuadSorterTest {

    @Test
    void sortsBackToFront16And20ByteStridesFromCustomRef() {
        for (int stride : new int[]{TranslucentQuadSorter.STRIDE_16, TranslucentQuadSorter.STRIDE_20}) {
            boolean use20 = stride == TranslucentQuadSorter.STRIDE_20;
            byte[] buf = new byte[3 * stride * 4];
            // Near (z=1), far (z=14), mid (z=7) relative to ref=(8,8,0).
            writeQuadBytes(buf, 0, stride, 8, 8, 1, 0x80000001, use20);
            writeQuadBytes(buf, 1, stride, 8, 8, 14, 0x80000002, use20);
            writeQuadBytes(buf, 2, stride, 8, 8, 7, 0x80000003, use20);

            TranslucentQuadSorter.sortBackToFront(buf, 3, stride, 8.0f, 8.0f, 0.0f);

            assertEquals(0x80000002, readQuadColor0(buf, 0, stride));
            assertEquals(0x80000003, readQuadColor0(buf, 1, stride));
            assertEquals(0x80000001, readQuadColor0(buf, 2, stride));
        }
    }

    @Test
    void defaultSectionCenterSortsOuterToInner() {
        int stride = TranslucentQuadSorter.STRIDE_16;
        byte[] buf = new byte[3 * stride * 4];
        writeQuadBytes(buf, 0, stride, 8.0f, 8.0f, 8.0f, 0x80AA0001, false);  // dist 0
        writeQuadBytes(buf, 1, stride, 0.5f, 0.5f, 0.5f, 0x80AA0002, false);  // outer corner
        writeQuadBytes(buf, 2, stride, 8.0f, 8.0f, 12.0f, 0x80AA0003, false); // dist 4

        TranslucentQuadSorter.sortBackToFront(buf, 3, stride);

        assertEquals(0x80AA0002, readQuadColor0(buf, 0, stride));
        assertEquals(0x80AA0003, readQuadColor0(buf, 1, stride));
        assertEquals(0x80AA0001, readQuadColor0(buf, 2, stride));
    }

    @Test
    void zeroAndSingleQuadAreNoOps() {
        int stride = TranslucentQuadSorter.STRIDE_16;
        byte[] empty = new byte[0];
        TranslucentQuadSorter.sortBackToFront(empty, 0, stride);

        byte[] single = new byte[stride * 4];
        writeQuadBytes(single, 0, stride, 3.0f, 4.0f, 5.0f, 0x80123456, false);
        byte[] snapshot = single.clone();
        TranslucentQuadSorter.sortBackToFront(single, 1, stride);
        assertArrayEquals(snapshot, single);
    }

    @Test
    void equalDistanceQuadsPreserveOriginalOrderForSmallAndLargeCounts() {
        for (int count : new int[]{8, 64}) {
            int stride = TranslucentQuadSorter.STRIDE_16;
            byte[] buf = new byte[count * stride * 4];
            for (int q = 0; q < count; q++) {
                // Exact same centroid (2, 2, 2) for every quad; unique color tags index.
                writeQuadBytes(buf, q, stride, 2.0f, 2.0f, 2.0f, 0x80000000 | q, false);
            }
            TranslucentQuadSorter.sortBackToFront(buf, count, stride, 8.0f, 8.0f, 8.0f);
            for (int q = 0; q < count; q++) {
                assertEquals(0x80000000 | q, readQuadColor0(buf, q, stride));
            }
        }
    }

    @Test
    void largeRandomSortIsNonIncreasingAndPreservesExactQuadBytes() {
        int count = 256;
        int stride = TranslucentQuadSorter.STRIDE_20;
        int quadBytes = stride * 4;
        byte[] buf = new byte[count * quadBytes];
        byte[][] originals = new byte[count][];
        Random rng = new Random(42L);
        for (int q = 0; q < count; q++) {
            float cx = rng.nextFloat() * 16.0f;
            float cy = rng.nextFloat() * 16.0f;
            float cz = rng.nextFloat() * 16.0f;
            writeQuadBytes(buf, q, stride, cx, cy, cz, 0x80000000 | q, true);
            originals[q] = Arrays.copyOfRange(buf, q * quadBytes, (q + 1) * quadBytes);
        }

        TranslucentQuadSorter.sortBackToFront(buf, count, stride, 8.0f, 8.0f, 8.0f);

        float prevDistSq = Float.POSITIVE_INFINITY;
        boolean[] seen = new boolean[count];
        for (int i = 0; i < count; i++) {
            int tag = readQuadColor0(buf, i, stride) & 0xFFFF;
            assertTrue(tag >= 0 && tag < count && !seen[tag], "Duplicate or invalid quad tag: " + tag);
            seen[tag] = true;
            byte[] actual = Arrays.copyOfRange(buf, i * quadBytes, (i + 1) * quadBytes);
            assertArrayEquals(originals[tag], actual);

            float distSq = readCentroidDistSq(buf, i * quadBytes, stride, 8.0f, 8.0f, 8.0f);
            assertTrue(distSq <= prevDistSq, "Out of order at index " + i + ": " + distSq + " > " + prevDistSq);
            prevDistSq = distSq;
        }
    }

    private static void writeQuadBytes(
            byte[] dst, int quadIdx, int stride, float cx, float cy, float cz, int color, boolean use20) {
        int vertInts = stride >>> 2;
        int[] quadInts = new int[vertInts * 4];
        DirectTerrainPackMath.writePackedVertex(quadInts, 0, cx - 0.5f, cy - 0.5f, cz, color, 0f, 0f, 0, use20);
        DirectTerrainPackMath.writePackedVertex(quadInts, vertInts, cx - 0.5f, cy + 0.5f, cz, color, 0f, 1f, 0, use20);
        DirectTerrainPackMath.writePackedVertex(quadInts, vertInts * 2, cx + 0.5f, cy + 0.5f, cz, color, 1f, 1f, 0, use20);
        DirectTerrainPackMath.writePackedVertex(quadInts, vertInts * 3, cx + 0.5f, cy - 0.5f, cz, color, 1f, 0f, 0, use20);
        ByteBuffer bb = ByteBuffer.wrap(dst, quadIdx * stride * 4, stride * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int v : quadInts) {
            bb.putInt(v);
        }
    }

    private static int readQuadColor0(byte[] data, int quadIdx, int stride) {
        return ByteBuffer.wrap(data, quadIdx * stride * 4 + 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static float readCentroidDistSq(byte[] data, int off, int stride, float refX, float refY, float refZ) {
        ByteBuffer bb = ByteBuffer.wrap(data, off, stride * 4).order(ByteOrder.LITTLE_ENDIAN);
        float sx = 0, sy = 0, sz = 0;
        for (int v = 0; v < 4; v++) {
            int w0 = bb.getInt(v * stride);
            int w1 = bb.getInt(v * stride + 4);
            sx += (w0 & 0xFFFF) / DirectTerrainPackMath.POS_SCALE - DirectTerrainPackMath.POS_OFFSET;
            sy += ((w0 >>> 16) & 0xFFFF) / DirectTerrainPackMath.POS_SCALE - DirectTerrainPackMath.POS_OFFSET;
            sz += (w1 & 0xFFFF) / DirectTerrainPackMath.POS_SCALE - DirectTerrainPackMath.POS_OFFSET;
        }
        float dx = sx * 0.25f - refX;
        float dy = sy * 0.25f - refY;
        float dz = sz * 0.25f - refZ;
        return dx * dx + dy * dy + dz * dz;
    }
}
