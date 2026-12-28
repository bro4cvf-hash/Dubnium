package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * Pure JUnit 5 tests (no Minecraft bootstrap) for {@link GpuEntityPassRouter},
 * {@link GpuEntityUniformsAndSort}, and affine 4x3 part transform golden vectors.
 */
final class GpuEntityRoutingAndMathTest {

    private static final int STRIDE = 96;
    private static final float INV_16 = 1.0f / 16.0f;

    @Test
    void resolvePassWithCutoutCullFixEnabled() {
        assertEquals(GpuEntityPassRouter.PASS_SOLID, GpuEntityPassRouter.resolvePass(0, true));
        assertEquals(
            GpuEntityPassRouter.PASS_CUTOUT_CULL,
            GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_CUTOUT_DISCARD, true));
        assertEquals(
            GpuEntityPassRouter.PASS_CUTOUT,
            GpuEntityPassRouter.resolvePass(
                GpuEntityPassRouter.FLAG_CUTOUT_DISCARD | GpuEntityPassRouter.FLAG_NO_BACKFACE_CULL, true));
        assertEquals(
            GpuEntityPassRouter.PASS_CUTOUT,
            GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_NO_BACKFACE_CULL, true));
        assertEquals(
            GpuEntityPassRouter.PASS_TRANSLUCENT,
            GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_TRANSLUCENT, true));
        assertEquals(
            GpuEntityPassRouter.PASS_TRANSLUCENT,
            GpuEntityPassRouter.resolvePass(
                GpuEntityPassRouter.FLAG_CUTOUT_DISCARD | GpuEntityPassRouter.FLAG_TRANSLUCENT, true));
        assertEquals(
            GpuEntityPassRouter.PASS_TRANSLUCENT,
            GpuEntityPassRouter.resolvePass(
                GpuEntityPassRouter.FLAG_EMISSIVE
                    | GpuEntityPassRouter.FLAG_CUTOUT_DISCARD
                    | GpuEntityPassRouter.FLAG_TRANSLUCENT,
                true));
        assertEquals(
            GpuEntityPassRouter.PASS_DECAL,
            GpuEntityPassRouter.resolvePass(
                GpuEntityPassRouter.FLAG_DEPTH_BIAS | GpuEntityPassRouter.FLAG_TRANSLUCENT, true));
        assertEquals(
            GpuEntityPassRouter.PASS_GLINT,
            GpuEntityPassRouter.resolvePass(
                GpuEntityPassRouter.FLAG_GLINT | GpuEntityPassRouter.FLAG_NO_BACKFACE_CULL, true));
        assertEquals(
            GpuEntityPassRouter.PASS_GLINT,
            GpuEntityPassRouter.resolvePass(
                GpuEntityPassRouter.FLAG_GLINT
                    | GpuEntityPassRouter.FLAG_ARMOR_GLINT
                    | GpuEntityPassRouter.FLAG_DEPTH_BIAS
                    | GpuEntityPassRouter.FLAG_TRANSLUCENT,
                true));
    }

    @Test
    void resolvePassWithLegacyFlagDisabled() {
        assertEquals(GpuEntityPassRouter.PASS_SOLID, GpuEntityPassRouter.resolvePass(0, false));
        assertEquals(
            GpuEntityPassRouter.PASS_CUTOUT,
            GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_CUTOUT_DISCARD, false));
        assertEquals(
            GpuEntityPassRouter.PASS_CUTOUT,
            GpuEntityPassRouter.resolvePass(
                GpuEntityPassRouter.FLAG_CUTOUT_DISCARD | GpuEntityPassRouter.FLAG_NO_BACKFACE_CULL, false));
        assertEquals(
            GpuEntityPassRouter.PASS_CUTOUT,
            GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_NO_BACKFACE_CULL, false));
        assertEquals(
            GpuEntityPassRouter.PASS_TRANSLUCENT,
            GpuEntityPassRouter.resolvePass(
                GpuEntityPassRouter.FLAG_EMISSIVE
                    | GpuEntityPassRouter.FLAG_CUTOUT_DISCARD
                    | GpuEntityPassRouter.FLAG_TRANSLUCENT,
                false));
        assertEquals(
            GpuEntityPassRouter.PASS_DECAL,
            GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_DEPTH_BIAS, false));
        assertEquals(
            GpuEntityPassRouter.PASS_GLINT,
            GpuEntityPassRouter.resolvePass(GpuEntityPassRouter.FLAG_GLINT, false));
    }

    @Test
    void packLightOverlayPacksFourUnsignedBytes() {
        int light = (0xF0 << 16) | 0x40;
        int overlay = (0x0A << 16) | 0x05;
        assertEquals(0x0A05F040, GpuEntityUniformsAndSort.packLightOverlay(light, overlay));

        int masked = GpuEntityUniformsAndSort.packLightOverlay(0x12345678, 0x9ABCDEF0);
        assertEquals(0xBCF03478, masked);
    }

    @Test
    void sortTranslucentBackToFrontJavaAlreadySortedReturnsFalse() {
        ByteBuffer src = ByteBuffer.allocateDirect(3 * STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer dst = ByteBuffer.allocateDirect(3 * STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        writeRecord(src, 0, 5.0f, 0.0f, 0.0f, 100);
        writeRecord(src, 1, 3.0f, 0.0f, 0.0f, 200);
        writeRecord(src, 2, 1.0f, 0.0f, 0.0f, 300);

        boolean sorted = GpuEntityUniformsAndSort.sortTranslucentBackToFrontJava(
            src, dst, 3, new int[3], new int[3], new float[3]);
        assertFalse(sorted);
    }

    @Test
    void sortTranslucentBackToFrontJavaOrdersDescendingAndIsStable() {
        ByteBuffer src = ByteBuffer.allocateDirect(6 * STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer dst = ByteBuffer.allocateDirect(6 * STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        // Tie at distSq = 25 (ids 10, 11, 12), far at 100 (id 20), near at 1 (id 30), tie at 25 (id 13)
        writeRecord(src, 0, 0.0f, 0.0f, 1.0f, 30);
        writeRecord(src, 1, 3.0f, 4.0f, 0.0f, 10);
        writeRecord(src, 2, 10.0f, 0.0f, 0.0f, 20);
        writeRecord(src, 3, 5.0f, 0.0f, 0.0f, 11);
        writeRecord(src, 4, 0.0f, 5.0f, 0.0f, 12);
        writeRecord(src, 5, 0.0f, 3.0f, 4.0f, 13);

        boolean sorted = GpuEntityUniformsAndSort.sortTranslucentBackToFrontJava(
            src, dst, 6, new int[6], new int[6], new float[6]);
        assertTrue(sorted);

        int[] gotIds = new int[6];
        for (int i = 0; i < 6; i++) {
            gotIds[i] = dst.getInt(i * STRIDE + 48);
        }
        assertArrayEquals(new int[] {20, 10, 11, 12, 13, 30}, gotIds);
    }

    @Test
    void sortTranslucentBackToFrontJavaLargeInputUsesMergeSortStably() {
        int count = 40;
        ByteBuffer src = ByteBuffer.allocateDirect(count * STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer dst = ByteBuffer.allocateDirect(count * STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) {
            // 4 distance buckets repeated in order so merge sort stability is exercised (>16 threshold).
            float z = (i % 4) + 1.0f;
            writeRecord(src, i, 0.0f, 0.0f, z, i);
        }

        boolean sorted = GpuEntityUniformsAndSort.sortTranslucentBackToFrontJava(
            src, dst, count, new int[count], new int[count], new float[count]);
        assertTrue(sorted);

        float prevDist = Float.POSITIVE_INFINITY;
        int prevId = -1;
        for (int i = 0; i < count; i++) {
            int base = i * STRIDE;
            float z = dst.getFloat(base + 44);
            float d = z * z;
            int id = dst.getInt(base + 48);
            assertTrue(d <= prevDist, "Distances must be non-increasing");
            if (d == prevDist) {
                assertTrue(id > prevId, "Equal distances must preserve input order (stable)");
            }
            prevDist = d;
            prevId = id;
        }
    }

    @Test
    void affine4x3GoldenVectorsMatchPartWalkerFormula() {
        float[] identity = {
            1, 0, 0, 0,
            0, 1, 0, 0,
            0, 0, 1, 0
        };
        // 1. Translation-only (16, -32, 8) -> (1, -2, 0.5)
        float[] tOnly = applyPartTransform(identity, 16.0f, -32.0f, 8.0f, 0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 1.0f);
        assertMatClose(new float[] {
            1, 0, 0, 1.0f,
            0, 1, 0, -2.0f,
            0, 0, 1, 0.5f
        }, tOnly, 1e-6f);

        // 2. 90-degree Y rotation + non-uniform scale (2, 3, 4)
        float halfPi = (float) (Math.PI * 0.5);
        float[] ryScale = applyPartTransform(identity, 0.0f, 16.0f, 0.0f, 0.0f, halfPi, 0.0f, 2.0f, 3.0f, 4.0f);
        assertMatClose(new float[] {
            0.0f, 0.0f, 4.0f, 0.0f,
            0.0f, 3.0f, 0.0f, 1.0f,
            -2.0f, 0.0f, 0.0f, 0.0f
        }, ryScale, 1e-5f);

        // 3. Chained parent -> child ZYX + scale golden vector for native Wave 2 cross-check.
        float[] parent = applyPartTransform(identity, 8.0f, -4.0f, 16.0f, 0.3f, -0.5f, 0.2f, 1.5f, 0.5f, 2.0f);
        float[] child = applyPartTransform(parent, -4.0f, 12.0f, 6.0f, -0.4f, 0.7f, -0.1f, 0.8f, 1.2f, 0.6f);
        // Verify child origin equals parent * (tx, ty, tz, 1)
        float tx = -4.0f * INV_16, ty = 12.0f * INV_16, tz = 6.0f * INV_16;
        assertEquals(parent[0] * tx + parent[1] * ty + parent[2] * tz + parent[3], child[3], 1e-6f);
        assertEquals(parent[4] * tx + parent[5] * ty + parent[6] * tz + parent[7], child[7], 1e-6f);
        assertEquals(parent[8] * tx + parent[9] * ty + parent[10] * tz + parent[11], child[11], 1e-6f);
    }

    /** Reference implementation matching {@code GpuEntityPartWalker.walkPart} exactly. */
    private static float[] applyPartTransform(
            float[] p, float x, float y, float z,
            float xRot, float yRot, float zRot,
            float xScale, float yScale, float zScale) {
        float tx = x * INV_16, ty = y * INV_16, tz = z * INV_16;
        float cm03 = p[0] * tx + p[1] * ty + p[2] * tz + p[3];
        float cm13 = p[4] * tx + p[5] * ty + p[6] * tz + p[7];
        float cm23 = p[8] * tx + p[9] * ty + p[10] * tz + p[11];

        float cx = (float) Math.cos(xRot), sx = (float) Math.sin(xRot);
        float cy = (float) Math.cos(yRot), sy = (float) Math.sin(yRot);
        float cz = (float) Math.cos(zRot), sz = (float) Math.sin(zRot);
        float r00 = cy * cz, r01 = cz * sy * sx - sz * cx, r02 = cz * sy * cx + sz * sx;
        float r10 = cy * sz, r11 = sz * sy * sx + cz * cx, r12 = sz * sy * cx - cz * sx;
        float r20 = -sy,     r21 = cy * sx,                r22 = cy * cx;

        float cm00 = (p[0] * r00 + p[1] * r10 + p[2] * r20) * xScale;
        float cm01 = (p[0] * r01 + p[1] * r11 + p[2] * r21) * yScale;
        float cm02 = (p[0] * r02 + p[1] * r12 + p[2] * r22) * zScale;
        float cm10 = (p[4] * r00 + p[5] * r10 + p[6] * r20) * xScale;
        float cm11 = (p[4] * r01 + p[5] * r11 + p[6] * r21) * yScale;
        float cm12 = (p[4] * r02 + p[5] * r12 + p[6] * r22) * zScale;
        float cm20 = (p[8] * r00 + p[9] * r10 + p[10] * r20) * xScale;
        float cm21 = (p[8] * r01 + p[9] * r11 + p[10] * r21) * yScale;
        float cm22 = (p[8] * r02 + p[9] * r12 + p[10] * r22) * zScale;
        return new float[] {cm00, cm01, cm02, cm03, cm10, cm11, cm12, cm13, cm20, cm21, cm22, cm23};
    }

    private static void assertMatClose(float[] expected, float[] actual, float eps) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], eps, "Mismatch at index " + i);
        }
    }

    private static void writeRecord(ByteBuffer buf, int index, float m03, float m13, float m23, int id) {
        int base = index * STRIDE;
        buf.putFloat(base + 12, m03);
        buf.putFloat(base + 28, m13);
        buf.putFloat(base + 44, m23);
        buf.putInt(base + 48, id);
    }
}
