package com.xgdt.dx12.terrain;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

class NearestPlaneOrderTest {
    private static int quantize(float localCoord) {
        int q = Math.round((localCoord + 16.0f) * 1024.0f);
        return Math.max(0, Math.min(65535, q));
    }

    private static void writeQuad(
            ByteBuffer buf,
            int quadIndex,
            int stride,
            float x,
            float y,
            float z,
            int tagColor,
            int light,
            float u,
            float v) {
        int qOff = quadIndex * stride * 4;
        for (int vert = 0; vert < 4; vert++) {
            int off = qOff + vert * stride;
            buf.putShort(off, (short) quantize(x));
            buf.putShort(off + 2, (short) quantize(y));
            buf.putShort(off + 4, (short) quantize(z));
            buf.putShort(off + 6, (short) (light + vert));
            buf.putInt(off + 8, tagColor + vert);
            if (stride == GpuTerrainVertexPacker.PACKED_STRIDE_20) {
                buf.putFloat(off + 12, u + vert * 0.01f);
                buf.putFloat(off + 16, v + vert * 0.02f);
            } else {
                buf.putShort(off + 12, (short) Math.round((u + vert * 0.01f) * 65535.0f));
                buf.putShort(off + 14, (short) Math.round((v + vert * 0.02f) * 65535.0f));
            }
        }
    }

    private static byte[] readQuadBytes(ByteBuffer buf, int quadIndex, int stride) {
        int quadBytes = stride * 4;
        int off = quadIndex * quadBytes;
        byte[] out = new byte[quadBytes];
        for (int i = 0; i < quadBytes; i++) {
            out[i] = buf.get(off + i);
        }
        return out;
    }

    private static int readQuadTag(ByteBuffer buf, int quadIndex, int stride) {
        return buf.getInt(quadIndex * stride * 4 + 8);
    }

    @Test
    void sortsAllCardinalBucketsFrontToBackAndPreserves16BAnd20BBytes() {
        int[] strides = {
                GpuTerrainVertexPacker.PACKED_STRIDE_16,
                GpuTerrainVertexPacker.PACKED_STRIDE_20
        };
        float[] coords = {2.0f, 15.0f, 0.5f, 8.0f};
        // Expected order for positive normals (+X, +Y, +Z): descending coord
        int[] expectedPos = {1, 3, 0, 2};
        // Expected order for negative normals (-X, -Y, -Z): ascending coord (descending along -normal)
        int[] expectedNeg = {2, 0, 3, 1};

        for (int stride : strides) {
            for (int bucket = 0; bucket < NearestPlaneOrder.CARDINAL_BUCKET_COUNT; bucket++) {
                int quadBytes = stride * 4;
                ByteBuffer buf = ByteBuffer.allocateDirect(coords.length * quadBytes)
                        .order(ByteOrder.LITTLE_ENDIAN);
                byte[][] original = new byte[coords.length][];

                int axis = bucket >>> 1;
                for (int i = 0; i < coords.length; i++) {
                    float x = axis == 0 ? coords[i] : 4.0f;
                    float y = axis == 1 ? coords[i] : 5.0f;
                    float z = axis == 2 ? coords[i] : 6.0f;
                    writeQuad(buf, i, stride, x, y, z, 0x1000 * (i + 1), 0x1100 + i * 16, 0.1f + i * 0.1f, 0.2f + i * 0.05f);
                    original[i] = readQuadBytes(buf, i, stride);
                }

                boolean reordered = NearestPlaneOrder.sortBucket(buf, 0, coords.length, stride, bucket);
                assertTrue(reordered, "Expected reorder for bucket " + bucket + " stride " + stride);

                int[] expected = (bucket & 1) == 0 ? expectedPos : expectedNeg;
                for (int i = 0; i < expected.length; i++) {
                    assertArrayEquals(
                            original[expected[i]],
                            readQuadBytes(buf, i, stride),
                            "Byte mismatch at bucket " + bucket + " stride " + stride + " slot " + i);
                }
            }
        }
    }

    @Test
    void earlyExitsWhenAlreadySortedOrTooSmallOrUnoriented() {
        int stride = GpuTerrainVertexPacker.PACKED_STRIDE_16;
        ByteBuffer buf = ByteBuffer.allocateDirect(3 * stride * 4).order(ByteOrder.LITTLE_ENDIAN);
        // Already sorted descending for +X
        writeQuad(buf, 0, stride, 14.0f, 1.0f, 1.0f, 100, 0, 0.1f, 0.1f);
        writeQuad(buf, 1, stride, 7.0f, 1.0f, 1.0f, 200, 0, 0.2f, 0.2f);
        writeQuad(buf, 2, stride, 1.0f, 1.0f, 1.0f, 300, 0, 0.3f, 0.3f);

        assertFalse(NearestPlaneOrder.sortBucket(buf, 0, 3, stride, 0));
        assertFalse(NearestPlaneOrder.sortBucket(buf, 0, 1, stride, 0));
        assertFalse(NearestPlaneOrder.sortBucket(buf, 0, 3, stride, 6));
        assertEquals(100, readQuadTag(buf, 0, stride));
        assertEquals(200, readQuadTag(buf, 1, stride));
        assertEquals(300, readQuadTag(buf, 2, stride));
    }

    @Test
    void preservesTieStabilityWithinSameQuantizedPlane() {
        int stride = GpuTerrainVertexPacker.PACKED_STRIDE_20;
        ByteBuffer buf = ByteBuffer.allocateDirect(5 * stride * 4).order(ByteOrder.LITTLE_ENDIAN);
        // Two quads share plane at x=10.0 (+ tiny sub-step diff within 1/32 block),
        // two quads share plane at x=2.0, interleaved so sorting must occur.
        writeQuad(buf, 0, stride, 2.000f, 0.0f, 0.0f, 10, 0, 0.1f, 0.1f);
        writeQuad(buf, 1, stride, 10.000f, 0.0f, 0.0f, 20, 0, 0.2f, 0.2f);
        writeQuad(buf, 2, stride, 2.010f, 0.0f, 0.0f, 30, 0, 0.3f, 0.3f);
        writeQuad(buf, 3, stride, 10.010f, 0.0f, 0.0f, 40, 0, 0.4f, 0.4f);
        writeQuad(buf, 4, stride, 10.005f, 0.0f, 0.0f, 50, 0, 0.5f, 0.5f);

        assertTrue(NearestPlaneOrder.sortBucket(buf, 0, 5, stride, 0));
        // Plane 10 quads keep original relative order: 20, 40, 50
        assertEquals(20, readQuadTag(buf, 0, stride));
        assertEquals(40, readQuadTag(buf, 1, stride));
        assertEquals(50, readQuadTag(buf, 2, stride));
        // Plane 2 quads keep original relative order: 10, 30
        assertEquals(10, readQuadTag(buf, 3, stride));
        assertEquals(30, readQuadTag(buf, 4, stride));
    }
}
