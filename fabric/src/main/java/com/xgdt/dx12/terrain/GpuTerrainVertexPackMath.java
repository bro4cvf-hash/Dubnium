package com.xgdt.dx12.terrain;

import java.nio.ByteBuffer;

/**
 * Low-level vertex validation, normal-bucket classification, and 16B/20B quad packing
 * helpers for {@link GpuTerrainVertexPacker}.
 */
final class GpuTerrainVertexPackMath {
    static final int MC_BLOCK_STRIDE = GpuTerrainVertexPacker.MC_BLOCK_STRIDE;
    static final int PACKED_STRIDE_16 = GpuTerrainVertexPacker.PACKED_STRIDE_16;
    static final int PACKED_STRIDE_20 = GpuTerrainVertexPacker.PACKED_STRIDE_20;

    static final float POS_OFFSET = 16.0f;
    static final float POS_MIN = -16.0f;
    static final float POS_MAX = 47.99f;
    static final float POS_SCALE = 1024.0f;
    private static final float NORMAL_AXIS_THRESHOLD = 0.99f;
    private static final float NORMAL_AXIS_THRESHOLD_SQ = NORMAL_AXIS_THRESHOLD * NORMAL_AXIS_THRESHOLD;
    private static final float NORMAL_EPSILON_SQ = 1e-12f;

    private GpuTerrainVertexPackMath() {}

    static boolean classifyAndValidate(
            ByteBuffer src, int baseOff, int quadCount,
            boolean isCutout, boolean use20ByteVerts, boolean allowDowngrade,
            byte[] outDest, GpuTerrainVertexPacker.PackResult res) {
        if (quadCount == 0) {
            return true;
        }
        final boolean checkDowngrade = isCutout && allowDowngrade && GpuTerrainMaterialClassifier.hasData();
        for (int q = 0; q < quadCount; q++) {
            int qOff = baseOff + (q << 2) * MC_BLOCK_STRIDE;

            float x0 = 0, y0 = 0, z0 = 0;
            float x1 = 0, y1 = 0, z1 = 0;
            float x2 = 0, y2 = 0, z2 = 0;
            float uMin = Float.POSITIVE_INFINITY, vMin = Float.POSITIVE_INFINITY;
            float uMax = Float.NEGATIVE_INFINITY, vMax = Float.NEGATIVE_INFINITY;

            for (int v = 0; v < 4; v++) {
                int vOff = qOff + v * MC_BLOCK_STRIDE;
                float x = src.getFloat(vOff);
                float y = src.getFloat(vOff + 4);
                float z = src.getFloat(vOff + 8);
                if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)
                        || x < POS_MIN || x > POS_MAX
                        || y < POS_MIN || y > POS_MAX
                        || z < POS_MIN || z > POS_MAX) {
                    return false;
                }

                float u = src.getFloat(vOff + 16);
                float vv = src.getFloat(vOff + 20);
                if (!Float.isFinite(u) || !Float.isFinite(vv)) {
                    return false;
                }
                if (!use20ByteVerts && (u < 0.0f || u > 1.0f || vv < 0.0f || vv > 1.0f)) {
                    return false;
                }

                if (x < res.localMinX) res.localMinX = x;
                if (y < res.localMinY) res.localMinY = y;
                if (z < res.localMinZ) res.localMinZ = z;
                if (x > res.localMaxX) res.localMaxX = x;
                if (y > res.localMaxY) res.localMaxY = y;
                if (z > res.localMaxZ) res.localMaxZ = z;

                if (u < uMin) uMin = u;
                if (vv < vMin) vMin = vv;
                if (u > uMax) uMax = u;
                if (vv > vMax) vMax = vv;

                if (v == 0) {
                    x0 = x; y0 = y; z0 = z;
                } else if (v == 1) {
                    x1 = x; y1 = y; z1 = z;
                } else if (v == 2) {
                    x2 = x; y2 = y; z2 = z;
                }
            }

            int bucket = classifyNormalBucket(x0, y0, z0, x1, y1, z1, x2, y2, z2);
            if (isCutout) {
                boolean downgrade = checkDowngrade
                        && GpuTerrainMaterialClassifier.isQuadOpaque(uMin, vMin, uMax, vMax);
                if (downgrade) {
                    outDest[q] = (byte) (0x80 | bucket);
                    res.solidBucketQuadCounts[bucket]++;
                    res.downgradedQuadCount++;
                } else {
                    outDest[q] = (byte) bucket;
                    res.cutoutBucketQuadCounts[bucket]++;
                }
            } else {
                outDest[q] = (byte) bucket;
                res.solidBucketQuadCounts[bucket]++;
            }
        }
        return true;
    }

    static int classifyNormalBucket(
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2) {
        float e1x = x1 - x0, e1y = y1 - y0, e1z = z1 - z0;
        float e2x = x2 - x0, e2y = y2 - y0, e2z = z2 - z0;
        float nx = e1y * e2z - e1z * e2y;
        float ny = e1z * e2x - e1x * e2z;
        float nz = e1x * e2y - e1y * e2x;
        float lenSq = nx * nx + ny * ny + nz * nz;
        if (lenSq <= NORMAL_EPSILON_SQ) {
            return 6;
        }
        // Avoid Math.sqrt() by comparing squared components against threshold^2 * lenSq.
        float threshSq = NORMAL_AXIS_THRESHOLD_SQ * lenSq;
        if (nx * nx >= threshSq) return nx > 0.0f ? 0 : 1; // +X / -X
        if (ny * ny >= threshSq) return ny > 0.0f ? 2 : 3; // +Y / -Y
        if (nz * nz >= threshSq) return nz > 0.0f ? 4 : 5; // +Z / -Z
        return 6; // unoriented
    }

    static void packQuad(
            ByteBuffer src, int srcQuadOff,
            ByteBuffer dst, int dstQuadOff,
            boolean use20ByteVerts) {
        int stride = use20ByteVerts ? PACKED_STRIDE_20 : PACKED_STRIDE_16;
        for (int v = 0; v < 4; v++) {
            int sOff = srcQuadOff + v * MC_BLOCK_STRIDE;
            int dOff = dstQuadOff + v * stride;

            float x = src.getFloat(sOff);
            float y = src.getFloat(sOff + 4);
            float z = src.getFloat(sOff + 8);
            int color = src.getInt(sOff + 12);
            float u = src.getFloat(sOff + 16);
            float vv = src.getFloat(sOff + 20);
            int uv2x = src.getShort(sOff + 24);
            int uv2y = src.getShort(sOff + 26);

            int px = clampU16(Math.round((x + POS_OFFSET) * POS_SCALE));
            int py = clampU16(Math.round((y + POS_OFFSET) * POS_SCALE));
            int pz = clampU16(Math.round((z + POS_OFFSET) * POS_SCALE));
            int light = clampU8(uv2x) | (clampU8(uv2y) << 8);

            dst.putShort(dOff, (short) px);
            dst.putShort(dOff + 2, (short) py);
            dst.putShort(dOff + 4, (short) pz);
            dst.putShort(dOff + 6, (short) light);
            dst.putInt(dOff + 8, color);

            if (use20ByteVerts) {
                dst.putFloat(dOff + 12, u);
                dst.putFloat(dOff + 16, vv);
            } else {
                int pu = clampU16(Math.round(u * 65535.0f));
                int pv = clampU16(Math.round(vv * 65535.0f));
                dst.putShort(dOff + 12, (short) pu);
                dst.putShort(dOff + 14, (short) pv);
            }
        }
    }

    static int clampU8(int value) {
        if (value < 0) return 0;
        if (value > 255) return 255;
        return value;
    }

    static int clampU16(int value) {
        if (value < 0) return 0;
        if (value > 65535) return 65535;
        return value;
    }
}
