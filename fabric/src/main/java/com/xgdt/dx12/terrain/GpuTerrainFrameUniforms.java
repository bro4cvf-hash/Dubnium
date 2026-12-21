package com.xgdt.dx12.terrain;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Packs the 256B per-frame uniform buffer and 176B per-section descriptor staging buffer.
 */
final class GpuTerrainFrameUniforms {
    final ByteBuffer frameUniformsStaging =
            ByteBuffer.allocateDirect(GpuTerrainConstants.FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    void writeFrameUniforms(
            org.joml.Matrix4fc m,
            double camX, double camY, double camZ,
            float nearPlane, float farPlane,
            int hizWidth, int hizHeight, int hizMipCount,
            int sectionCount, int maxSolidArgs, int maxCutoutArgs,
            float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd, float alphaCutoff, int flags) {
        ByteBuffer buf = frameUniformsStaging;
        buf.clear();

        // 0: float[16] viewProj (JOML column-major)
        m.get(0, buf);

        // 64: float[24] 6 normalized inward-facing frustum planes via Gribb-Hartmann.
        // Rows from column-major JOML Matrix4fc:
        float r0x = m.m00(), r0y = m.m10(), r0z = m.m20(), r0w = m.m30();
        float r1x = m.m01(), r1y = m.m11(), r1z = m.m21(), r1w = m.m31();
        float r2x = m.m02(), r2y = m.m12(), r2z = m.m22(), r2w = m.m32();
        float r3x = m.m03(), r3y = m.m13(), r3z = m.m23(), r3w = m.m33();

        writePlane(buf, 64,  r3x + r0x, r3y + r0y, r3z + r0z, r3w + r0w); // Left:   x >= -w
        writePlane(buf, 80,  r3x - r0x, r3y - r0y, r3z - r0z, r3w - r0w); // Right:  x <=  w
        writePlane(buf, 96,  r3x + r1x, r3y + r1y, r3z + r1z, r3w + r1w); // Bottom: y >= -w
        writePlane(buf, 112, r3x - r1x, r3y - r1y, r3z - r1z, r3w - r1w); // Top:    y <=  w
        // D3D12 / MC 26.2 Reverse-Z [0, 1] depth range (z_clip in [0, w_clip]):
        // Near plane (z_ndc = 1, z_clip <= w_clip): row3 - row2 >= 0
        // Far  plane (z_ndc = 0, z_clip >= 0):      row2 >= 0
        writePlane(buf, 128, r3x - r2x, r3y - r2y, r3z - r2z, r3w - r2w); // Near
        writePlane(buf, 144, r2x,       r2y,       r2z,       r2w);       // Far

        int camSecX = (int) Math.floor(camX / 16.0);
        int camSecY = (int) Math.floor(camY / 16.0);
        int camSecZ = (int) Math.floor(camZ / 16.0);
        float camFracX = (float) (camX - camSecX * 16.0);
        float camFracY = (float) (camY - camSecY * 16.0);
        float camFracZ = (float) (camZ - camSecZ * 16.0);

        // 160
        buf.putInt(160, camSecX);
        buf.putInt(164, camSecY);
        buf.putInt(168, camSecZ);
        buf.putFloat(172, camFracX);

        // 176
        buf.putFloat(176, camFracY);
        buf.putFloat(180, camFracZ);
        buf.putFloat(184, nearPlane);
        buf.putFloat(188, farPlane);

        // 192
        buf.putFloat(192, (float) hizWidth);
        buf.putFloat(196, (float) hizHeight);
        buf.putFloat(200, hizWidth > 0 ? 1.0f / hizWidth : 0.0f);
        buf.putFloat(204, hizHeight > 0 ? 1.0f / hizHeight : 0.0f);

        // 208
        buf.putInt(208, hizMipCount);
        buf.putInt(212, sectionCount);
        buf.putInt(216, maxSolidArgs);
        buf.putInt(220, maxCutoutArgs);

        // 224
        buf.putFloat(224, fogR);
        buf.putFloat(228, fogG);
        buf.putFloat(232, fogB);
        buf.putFloat(236, fogA);

        // 240
        buf.putFloat(240, fogStart);
        buf.putFloat(244, fogEnd);
        buf.putFloat(248, alphaCutoff);
        buf.putFloat(252, Float.intBitsToFloat(flags));
    }

    static int fillSectionDescriptor(
            ByteBuffer descStaging,
            GpuTerrainPendingOp op,
            int solidStart,
            int cutoutStart,
            int translucentStart,
            int translucentQuadCount,
            int fadeBits) {
        int flags = GpuTerrainConstants.FLAG_VALID;
        if (op.solidVertCount > 0) flags |= GpuTerrainConstants.FLAG_HAS_SOLID;
        if (op.cutoutVertCount > 0) flags |= GpuTerrainConstants.FLAG_HAS_CUTOUT;
        if (op.hasTranslucent || translucentQuadCount > 0) flags |= GpuTerrainConstants.FLAG_HAS_TRANSLUCENT;
        if (op.isFullCube) flags |= GpuTerrainConstants.FLAG_FULL_CUBE;

        descStaging.clear();
        descStaging.putInt(0, op.secX);
        descStaging.putInt(4, op.secY);
        descStaging.putInt(8, op.secZ);
        descStaging.putInt(12, flags);
        descStaging.putFloat(16, op.localMinX);
        descStaging.putFloat(20, op.localMinY);
        descStaging.putFloat(24, op.localMinZ);
        descStaging.putInt(28, op.solidBucketMask);
        descStaging.putFloat(32, op.localMaxX);
        descStaging.putFloat(36, op.localMaxY);
        descStaging.putFloat(40, op.localMaxZ);
        descStaging.putInt(44, op.cutoutBucketMask);

        int sBase = solidStart >= 0 ? solidStart : 0;
        int cBase = cutoutStart >= 0 ? cutoutStart : 0;
        for (int b = 0; b < GpuTerrainVertexPacker.BUCKET_COUNT; b++) {
            descStaging.putInt(48 + b * 4, op.solidBucketQuads[b] > 0 ? sBase + op.solidBucketOffsets[b] : 0);
            descStaging.putInt(76 + b * 4, op.solidBucketQuads[b]);
            descStaging.putInt(104 + b * 4, op.cutoutBucketQuads[b] > 0 ? cBase + op.cutoutBucketOffsets[b] : 0);
            descStaging.putInt(132 + b * 4, op.cutoutBucketQuads[b]);
        }

        int tBase = translucentStart >= 0 ? translucentStart : 0;
        descStaging.putInt(160, translucentQuadCount > 0 ? tBase : 0);
        descStaging.putInt(164, translucentQuadCount);
        descStaging.putInt(168, fadeBits);
        descStaging.putInt(172, 0);
        return flags;
    }

    private static void writePlane(ByteBuffer buf, int offset, float nx, float ny, float nz, float d) {
        float lenSq = nx * nx + ny * ny + nz * nz;
        if (lenSq > 1e-12f && Float.isFinite(lenSq)) {
            float invLen = (float) (1.0 / Math.sqrt(lenSq));
            buf.putFloat(offset, nx * invLen);
            buf.putFloat(offset + 4, ny * invLen);
            buf.putFloat(offset + 8, nz * invLen);
            buf.putFloat(offset + 12, d * invLen);
        } else {
            buf.putFloat(offset, 0.0f);
            buf.putFloat(offset + 4, 0.0f);
            buf.putFloat(offset + 8, 0.0f);
            buf.putFloat(offset + 12, 1.0f);
        }
    }
}
