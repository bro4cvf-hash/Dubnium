package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

final class GpuBePaletteTest {
    private static void writePart96(byte[] dst, int partIdx,
                                    float m00, float m01, float m02, float tx,
                                    float m10, float m11, float m12, float ty,
                                    float m20, float m21, float m22, float tz,
                                    int tint, int lightOverlay, int skin, int flags,
                                    int baseIdx, int idxCount, int baseVert,
                                    float u0, float v0, float u1, float v1, int bias) {
        ByteBuffer b = ByteBuffer.wrap(dst, partIdx * 96, 96).slice().order(ByteOrder.LITTLE_ENDIAN);
        b.putFloat(0, m00).putFloat(4, m01).putFloat(8, m02).putFloat(12, tx);
        b.putFloat(16, m10).putFloat(20, m11).putFloat(24, m12).putFloat(28, ty);
        b.putFloat(32, m20).putFloat(36, m21).putFloat(40, m22).putFloat(44, tz);
        b.putInt(48, tint).putInt(52, lightOverlay).putInt(56, skin).putInt(60, flags);
        b.putInt(64, baseIdx).putInt(68, idxCount).putInt(72, baseVert);
        b.putFloat(76, u0).putFloat(80, v0).putFloat(84, u1).putFloat(88, v1);
        b.putInt(92, bias);
    }

    @Test
    void deduplicatesBasesMeshesSpritesAndNormalizesNegZero() {
        GpuBePalette p = new GpuBePalette();
        int b0 = p.internBasis(1.0f, 0.0f, -0.0f, 0.0f, 1.0f, 0.0f, -0.0f, 0.0f, 1.0f);
        int b1 = p.internBasis(1.0f, -0.0f, 0.0f, -0.0f, 1.0f, -0.0f, 0.0f, -0.0f, 1.0f);
        int b2 = p.internBasis(-1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, -1.0f);
        assertEquals(0, b0);
        assertEquals(0, b1);
        assertEquals(1, b2);
        assertEquals(2, p.getBasisCount());

        int m0 = p.internMesh(12, 36, 100, 0);
        int m1 = p.internMesh(12, 36, 100, 0);
        int m2 = p.internMesh(48, 24, 200, 0);
        assertEquals(0, m0);
        assertEquals(0, m1);
        assertEquals(1, m2);
        assertEquals(2, p.getMeshCount());

        int s0 = p.internSprite(0.0f, -0.0f, 1.0f, 1.0f);
        int s1 = p.internSprite(-0.0f, 0.0f, 1.0f, 1.0f);
        int s2 = p.internSprite(0.25f, 0.5f, 0.75f, 1.0f);
        assertEquals(0, s0);
        assertEquals(0, s1);
        assertEquals(1, s2);
        assertEquals(2, p.getSpriteCount());
    }

    @Test
    void packs32ByteInstanceOffsetsAndFlagsExactly() {
        GpuBePalette p = new GpuBePalette();
        byte[] src = new byte[2 * 96];
        int flags0 = GpuEntityPassRouter.FLAG_CUTOUT_DISCARD
                | GpuEntityPassRouter.FLAG_EMISSIVE
                | GpuEntityPassRouter.FLAG_SPRITE_UV;
        writePart96(src, 0,
                1, 0, 0, 3.5f,
                0, 1, 0, 4.25f,
                0, 0, 1, 5.75f,
                0xAABBCCDD, 0x0011EFAB, 0x123, flags0,
                120, 36, 400,
                0.1f, 0.2f, 0.3f, 0.4f, 16);
        writePart96(src, 1,
                1, 0, 0, 7.0f,
                0, 1, 0, 8.0f,
                0, 0, 1, 9.0f,
                0xFFFFFFFF, 0x00001234, 0x45, 0,
                120, 36, 400,
                0.1f, 0.2f, 0.3f, 0.4f, 0);

        ByteBuffer out = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN);
        assertTrue(p.packFrom96B(src, 2, out));
        assertEquals(64, out.limit());

        assertEquals(3.5f, out.getFloat(0));
        assertEquals(4.25f, out.getFloat(4));
        assertEquals(5.75f, out.getFloat(8));
        assertEquals(0xAABBCCDD, out.getInt(12));
        int lsf0 = out.getInt(16);
        assertEquals(0xAB, lsf0 & 0xFF);
        assertEquals(0xEF, (lsf0 >>> 8) & 0xFF);
        assertEquals(0x123, (lsf0 >>> 16) & 0xFFF);
        assertTrue((lsf0 & GpuBePalette.BE_FLAG_CUTOUT_DISCARD) != 0);
        assertTrue((lsf0 & GpuBePalette.BE_FLAG_EMISSIVE) != 0);
        assertTrue((lsf0 & GpuBePalette.BE_FLAG_SPRITE_UV) != 0);
        assertTrue((lsf0 & GpuBePalette.BE_FLAG_SHULKER_LID_BIAS) != 0);
        assertEquals(0, out.getInt(20) & 0xFFFF);         // basisId
        assertEquals(0, (out.getInt(20) >>> 16) & 0xFFFF); // meshId
        assertEquals(0, out.getInt(24) & 0xFFFF);          // spriteId
        assertEquals(36, (out.getInt(24) >>> 16) & 0xFFFF);// indexCount
        assertEquals(16, out.getInt(28));                  // biasBucket

        // Second record reuses exact same basis/mesh/sprite and clears flag bits.
        int lsf1 = out.getInt(32 + 16);
        assertEquals(0x34, lsf1 & 0xFF);
        assertEquals(0x12, (lsf1 >>> 8) & 0xFF);
        assertEquals(0x45, (lsf1 >>> 16) & 0xFFF);
        assertEquals(0, lsf1 & (GpuBePalette.BE_FLAG_CUTOUT_DISCARD
                | GpuBePalette.BE_FLAG_EMISSIVE
                | GpuBePalette.BE_FLAG_SPRITE_UV
                | GpuBePalette.BE_FLAG_SHULKER_LID_BIAS));
        assertEquals(0, out.getInt(32 + 28));
        assertEquals(1, p.getBasisCount());
        assertEquals(1, p.getMeshCount());
        assertEquals(1, p.getSpriteCount());
    }

    @Test
    void writesFrameUniformsAndExtractsReverseZFrustumPlanes() {
        // Reverse-Z perspective matrix: zNear = 0.05 -> ndc 1, zFar = 256 -> ndc 0, looking down -Z.
        Matrix4f vp = new Matrix4f().perspective((float) Math.toRadians(70.0), 16.0f / 9.0f, 256.0f, 0.05f, true);
        ByteBuffer buf = ByteBuffer.allocateDirect(256).order(ByteOrder.LITTLE_ENDIAN);
        int flags = GpuBePalette.UF_REVERSE_Z | GpuBePalette.UF_ENABLE_HIZ | GpuBePalette.UF_ENABLE_DIST_CULL;

        GpuBePalette.writeFrameUniforms(
                buf, vp, 10.25, -3.5, 42.75,
                0.2f, 1.0f, -0.7f, -0.2f, 1.0f, 0.7f,
                0.5f, 0.6f, 0.7f, 1.0f,
                10.0f, 100.0f, 0.1f, flags, 64.0f);

        assertEquals(256, buf.limit());
        assertEquals(vp.m00(), buf.getFloat(0), 1e-6f);
        assertEquals(vp.m33(), buf.getFloat(60), 1e-6f);
        assertEquals(0.2f, buf.getFloat(160), 1e-6f);
        assertEquals(-0.2f, buf.getFloat(176), 1e-6f);
        assertEquals(0.5f, buf.getFloat(192), 1e-6f);
        assertEquals(10.0f, buf.getFloat(208), 1e-6f);
        assertEquals(100.0f, buf.getFloat(212), 1e-6f);
        assertEquals(0.1f, buf.getFloat(216), 1e-6f);
        assertEquals(flags, buf.getInt(220));
        assertEquals(10, buf.getInt(224));
        assertEquals(-4, buf.getInt(228));
        assertEquals(42, buf.getInt(232));
        assertEquals(0.25f, buf.getFloat(236), 1e-6f);
        assertEquals(0.5f, buf.getFloat(240), 1e-6f);
        assertEquals(0.75f, buf.getFloat(244), 1e-6f);
        assertEquals(4096.0f, buf.getFloat(248), 1e-4f);
        assertEquals(0, buf.getInt(252));

        // Point directly in front (0, 0, -10) passes all 6 inward-facing planes.
        assertTrue(insideAllPlanes(buf, 0.0f, 0.0f, -10.0f));
        // Point behind camera (0, 0, +10) fails near plane (offset 128).
        assertFalse(insidePlane(buf, 128, 0.0f, 0.0f, 10.0f));
    }

    @Test
    void handlesOverflowAndClear() {
        GpuBePalette p = new GpuBePalette();
        for (int i = 0; i < GpuBePalette.MAX_ENTRIES; i++) {
            assertEquals(i, p.internMesh(i, 6, 0, 0));
        }
        assertEquals(-1, p.internMesh(999999, 6, 0, 0));
        byte[] src = new byte[96];
        writePart96(src, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, -1, 0, 0, 0, 999999, 6, 0, 0, 0, 1, 1, 0);
        ByteBuffer out = ByteBuffer.allocateDirect(32).order(ByteOrder.LITTLE_ENDIAN);
        assertFalse(p.packFrom96B(src, 1, out));

        p.clear();
        assertEquals(0, p.getBasisCount());
        assertEquals(0, p.getMeshCount());
        assertEquals(0, p.getSpriteCount());
        assertEquals(0, p.getSyncedBasisCount());
        assertEquals(0, p.getSyncedMeshCount());
        assertEquals(0, p.getSyncedSpriteCount());
        assertEquals(0, p.internMesh(999999, 6, 0, 0));
    }

    private static boolean insidePlane(ByteBuffer buf, int off, float x, float y, float z) {
        return buf.getFloat(off) * x + buf.getFloat(off + 4) * y + buf.getFloat(off + 8) * z + buf.getFloat(off + 12) >= 0.0f;
    }

    private static boolean insideAllPlanes(ByteBuffer buf, float x, float y, float z) {
        for (int i = 0; i < 6; i++) {
            if (!insidePlane(buf, 64 + i * 16, x, y, z)) return false;
        }
        return true;
    }
}
