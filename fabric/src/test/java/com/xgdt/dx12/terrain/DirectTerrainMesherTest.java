package com.xgdt.dx12.terrain;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java parity tests verifying {@link DirectTerrainMesher} matches
 * {@link GpuTerrainVertexPacker} byte-for-byte without bootstrapping Minecraft.
 */
class DirectTerrainMesherTest {

    @AfterEach
    void cleanupClassifier() {
        GpuTerrainMaterialClassifier.clearSnapshot();
        GpuTerrainMaterialClassifier.clearKnownOpaqueRects();
    }

    private static void writeMcQuad(
            ByteBuffer vb,
            float[] xyz,
            int[] abgrColors,
            float[] uvs,
            int[] packedLights) {
        for (int v = 0; v < 4; v++) {
            vb.putFloat(xyz[v * 3]);
            vb.putFloat(xyz[v * 3 + 1]);
            vb.putFloat(xyz[v * 3 + 2]);
            vb.putInt(abgrColors[v]);
            vb.putFloat(uvs[v * 2]);
            vb.putFloat(uvs[v * 2 + 1]);
            vb.putShort((short) (packedLights[v] & 0xFFFF));
            vb.putShort((short) ((packedLights[v] >>> 16) & 0xFFFF));
        }
    }

    private static byte[] readSegmentBytes(MemorySegment seg, int len) {
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = seg.get(java.lang.foreign.ValueLayout.JAVA_BYTE, i);
        }
        return out;
    }

    private static byte[] readBufferBytes(ByteBuffer buf, int len) {
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = buf.get(i);
        }
        return out;
    }

    @Test
    void parity16ByteAnd20ByteSolidAndBuckets() {
        // One +Y quad and one +X quad.
        float[] upXyz = {
                0, 1, 0,
                0, 1, 1,
                1, 1, 1,
                1, 1, 0
        };
        float[] eastXyz = {
                2, 0, 0,
                2, 1, 0,
                2, 1, 1,
                2, 0, 1
        };
        int[] col = {0xFF112233, 0xFF445566, 0xFF778899, 0xFFAABBCC};
        float[] uv = {0.0f, 0.0f, 0.0f, 0.5f, 0.5f, 0.5f, 0.5f, 0.0f};
        int[] light = {(15 << 16) | 12, (14 << 16) | 10, (13 << 16) | 8, (12 << 16) | 6};

        ByteBuffer mcSolid = ByteBuffer.allocateDirect(8 * GpuTerrainVertexPacker.MC_BLOCK_STRIDE)
                .order(ByteOrder.LITTLE_ENDIAN);
        writeMcQuad(mcSolid, upXyz, col, uv, light);
        writeMcQuad(mcSolid, eastXyz, col, uv, light);
        mcSolid.flip();

        for (boolean use20 : new boolean[]{false, true}) {
            GpuTerrainVertexPacker.PackResult ref =
                    GpuTerrainVertexPacker.pack(mcSolid.duplicate(), 8, null, 0, use20, false);
            assertNotNull(ref);

            DirectTerrainMesher.DirectSectionBuilder builder = new DirectTerrainMesher.DirectSectionBuilder();
            builder.reset(use20, false);
            assertTrue(builder.pushQuad(
                    upXyz[0], upXyz[1], upXyz[2],
                    upXyz[3], upXyz[4], upXyz[5],
                    upXyz[6], upXyz[7], upXyz[8],
                    upXyz[9], upXyz[10], upXyz[11],
                    col[0], col[1], col[2], col[3],
                    uv[0], uv[1], uv[2], uv[3], uv[4], uv[5], uv[6], uv[7],
                    light[0], light[1], light[2], light[3],
                    -1, false, false, false));
            assertTrue(builder.pushQuad(
                    eastXyz[0], eastXyz[1], eastXyz[2],
                    eastXyz[3], eastXyz[4], eastXyz[5],
                    eastXyz[6], eastXyz[7], eastXyz[8],
                    eastXyz[9], eastXyz[10], eastXyz[11],
                    col[0], col[1], col[2], col[3],
                    uv[0], uv[1], uv[2], uv[3], uv[4], uv[5], uv[6], uv[7],
                    light[0], light[1], light[2], light[3],
                    0, false, false, false));

            assertFalse(builder.isOverflowOrInvalid());
            assertEquals(ref.solidVertexCount, builder.getSolidVertexCount());
            assertEquals(ref.solidBucketMask, builder.getSolidBucketMask());
            assertEquals(ref.localMinX, builder.getLocalMinX());
            assertEquals(ref.localMinY, builder.getLocalMinY());
            assertEquals(ref.localMinZ, builder.getLocalMinZ());
            assertEquals(ref.localMaxX, builder.getLocalMaxX());
            assertEquals(ref.localMaxY, builder.getLocalMaxY());
            assertEquals(ref.localMaxZ, builder.getLocalMaxZ());

            int expectedBytes = ref.solidVertexCount * ref.vertexStride;
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment dst = arena.allocate(expectedBytes);
                int written = builder.emitSolid(dst, 0);
                assertEquals(expectedBytes, written);
                assertArrayEquals(
                        readBufferBytes(ref.solidBuffer, expectedBytes),
                        readSegmentBytes(dst, expectedBytes));
            }
        }
    }

    @Test
    void cutoutDowngradeAndAnimatedSpriteSafety() {
        GpuTerrainMaterialClassifier.registerKnownOpaqueRect(0.0f, 0.0f, 0.5f, 0.5f);

        DirectTerrainMesher.DirectSectionBuilder builder = new DirectTerrainMesher.DirectSectionBuilder();
        builder.reset(false, true);

        // Static opaque cutout quad -> downgraded to SOLID.
        assertTrue(builder.pushQuad(
                0, 1, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF,
                0.0f, 0.0f, 0.0f, 0.5f, 0.5f, 0.5f, 0.5f, 0.0f,
                0, 0, 0, 0,
                2, true, false, false));
        assertEquals(1, builder.getDowngradedQuadCount());
        assertEquals(1, builder.getSolidQuadCount());
        assertEquals(0, builder.getCutoutQuadCount());

        // Animated opaque cutout quad -> MUST stay in CUTOUT.
        assertTrue(builder.pushQuad(
                0, 2, 0, 0, 2, 1, 1, 2, 1, 1, 2, 0,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF,
                0.0f, 0.0f, 0.0f, 0.5f, 0.5f, 0.5f, 0.5f, 0.0f,
                0, 0, 0, 0,
                2, true, false, true));
        assertEquals(1, builder.getDowngradedQuadCount());
        assertEquals(1, builder.getSolidQuadCount());
        assertEquals(1, builder.getCutoutQuadCount());
    }

    @Test
    void rejectsOutOfBoundsAndOutOfRangeUvFor16B() {
        DirectTerrainMesher.DirectSectionBuilder builder = new DirectTerrainMesher.DirectSectionBuilder();
        builder.reset(false, false);

        assertFalse(builder.pushQuad(
                -17.0f, 0, 0, 0, 0, 1, 1, 0, 1, 1, 0, 0,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF,
                0, 0, 0, 1, 1, 1, 1, 0,
                0, 0, 0, 0,
                2, false, false, false));
        assertTrue(builder.isOverflowOrInvalid());

        builder.reset(false, false);
        assertFalse(builder.pushQuad(
                0, 0, 0, 0, 0, 1, 1, 0, 1, 1, 0, 0,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF,
                0, 0, 0, 1.2f, 1, 1.2f, 1, 0,
                0, 0, 0, 0,
                2, false, false, false));
        assertTrue(builder.isOverflowOrInvalid());

        // 20B mode permits UVs outside [0, 1].
        builder.reset(true, false);
        assertTrue(builder.pushQuad(
                0, 0, 0, 0, 0, 1, 1, 0, 1, 1, 0, 0,
                0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF, 0xFFFFFFFF,
                0, 0, 0, 1.2f, 1, 1.2f, 1, 0,
                0, 0, 0, 0,
                2, false, false, false));
        assertFalse(builder.isOverflowOrInvalid());
    }

    @Test
    void translucentPreservesEmissionOrderAndMatchesPacker() {
        float[] q0 = {0, 0, 0, 0, 1, 0, 1, 1, 0, 1, 0, 0}; // -Z
        float[] q1 = {0, 1, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0}; // +Y
        int[] c0 = {0x80102030, 0x80102030, 0x80102030, 0x80102030};
        int[] c1 = {0x80405060, 0x80405060, 0x80405060, 0x80405060};
        float[] uv = {0, 0, 0, 1, 1, 1, 1, 0};
        int[] light = {0, 0, 0, 0};

        ByteBuffer mcTrans = ByteBuffer.allocateDirect(8 * GpuTerrainVertexPacker.MC_BLOCK_STRIDE)
                .order(ByteOrder.LITTLE_ENDIAN);
        writeMcQuad(mcTrans, q0, c0, uv, light);
        writeMcQuad(mcTrans, q1, c1, uv, light);
        mcTrans.flip();

        GpuTerrainVertexPacker.TranslucentPackResult ref =
                GpuTerrainVertexPacker.packTranslucent(mcTrans, 8, false);
        assertNotNull(ref);

        DirectTerrainMesher.DirectSectionBuilder builder = new DirectTerrainMesher.DirectSectionBuilder();
        builder.reset(false, false);
        assertTrue(builder.pushQuad(
                q0[0], q0[1], q0[2], q0[3], q0[4], q0[5],
                q0[6], q0[7], q0[8], q0[9], q0[10], q0[11],
                c0[0], c0[1], c0[2], c0[3],
                uv[0], uv[1], uv[2], uv[3], uv[4], uv[5], uv[6], uv[7],
                0, 0, 0, 0, 5, false, true, true));
        assertTrue(builder.pushQuad(
                q1[0], q1[1], q1[2], q1[3], q1[4], q1[5],
                q1[6], q1[7], q1[8], q1[9], q1[10], q1[11],
                c1[0], c1[1], c1[2], c1[3],
                uv[0], uv[1], uv[2], uv[3], uv[4], uv[5], uv[6], uv[7],
                0, 0, 0, 0, 2, false, true, true));

        int bytes = ref.translucentVertexCount * ref.vertexStride;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment dst = arena.allocate(bytes);
            assertEquals(bytes, builder.emitTranslucent(dst, 0));
            assertArrayEquals(
                    readBufferBytes(ref.translucentBuffer, bytes),
                    readSegmentBytes(dst, bytes));
        }
    }

    @Test
    void argbToAbgrSwapsRedAndBlueOnly() {
        assertEquals(0xFF332211, DirectTerrainMesher.argbToAbgr(0xFF112233));
        assertEquals(0x80CCBBAA, DirectTerrainMesher.argbToAbgr(0x80AABBCC));
    }
}
