package com.xgdt.dx12.terrain;

import com.xgdt.dx12.config.Dx12Config;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Core opaque and translucent packing passes for {@link GpuTerrainVertexPacker}.
 */
final class GpuTerrainVertexPackOps {
    private static final int MC_BLOCK_STRIDE = GpuTerrainVertexPacker.MC_BLOCK_STRIDE;
    private static final int BUCKET_COUNT = GpuTerrainVertexPacker.BUCKET_COUNT;

    private GpuTerrainVertexPackOps() {}

    static GpuTerrainVertexPacker.PackResult packOpaque(
            GpuTerrainVertexPackScratch s,
            ByteBuffer solidVb, int solidVertCount,
            ByteBuffer cutoutVb, int cutoutVertCount,
            boolean use20ByteVerts,
            boolean allowMaterialDowngrade) {
        if (solidVertCount < 0 || cutoutVertCount < 0) {
            return null;
        }
        if ((solidVertCount & 3) != 0 || (cutoutVertCount & 3) != 0) {
            return null;
        }
        if (solidVertCount > 0 && (solidVb == null || solidVb.remaining() < solidVertCount * MC_BLOCK_STRIDE)) {
            return null;
        }
        if (cutoutVertCount > 0 && (cutoutVb == null || cutoutVb.remaining() < cutoutVertCount * MC_BLOCK_STRIDE)) {
            return null;
        }

        GpuTerrainVertexPacker.PackResult res = s.result;
        res.reset(use20ByteVerts);

        int solidQuads = solidVertCount >>> 2;
        int cutoutQuads = cutoutVertCount >>> 2;
        s.ensureSolidQuads(solidQuads);
        s.ensureCutoutQuads(cutoutQuads);

        ByteOrder oldSolidOrder = null;
        int solidBase = 0;
        if (solidVb != null) {
            oldSolidOrder = solidVb.order();
            solidVb.order(ByteOrder.LITTLE_ENDIAN);
            solidBase = solidVb.position();
        }
        ByteOrder oldCutoutOrder = null;
        int cutoutBase = 0;
        if (cutoutVb != null) {
            oldCutoutOrder = cutoutVb.order();
            cutoutVb.order(ByteOrder.LITTLE_ENDIAN);
            cutoutBase = cutoutVb.position();
        }

        try {
            // Pass 1: validate every vertex, compute tight AABB, classify buckets & material downgrade.
            if (!GpuTerrainVertexPackMath.classifyAndValidate(solidVb, solidBase, solidQuads, false,
                    use20ByteVerts, false, s.solidQuadBucket, res)) {
                return null;
            }
            if (!GpuTerrainVertexPackMath.classifyAndValidate(cutoutVb, cutoutBase, cutoutQuads, true,
                    use20ByteVerts, allowMaterialDowngrade, s.cutoutQuadDest, res)) {
                return null;
            }

            // Compute bucket masks and prefix offsets (in vertices).
            int solidVertCursor = 0;
            int cutoutVertCursor = 0;
            for (int b = 0; b < BUCKET_COUNT; b++) {
                int sQuads = res.solidBucketQuadCounts[b];
                res.solidBucketOffsetVerts[b] = solidVertCursor;
                s.solidCursor[b] = solidVertCursor;
                if (sQuads > 0) {
                    res.solidBucketMask |= (1 << b);
                }
                solidVertCursor += (sQuads << 2);

                int cQuads = res.cutoutBucketQuadCounts[b];
                res.cutoutBucketOffsetVerts[b] = cutoutVertCursor;
                s.cutoutCursor[b] = cutoutVertCursor;
                if (cQuads > 0) {
                    res.cutoutBucketMask |= (1 << b);
                }
                cutoutVertCursor += (cQuads << 2);
            }

            res.solidVertexCount = solidVertCursor;
            res.cutoutVertexCount = cutoutVertCursor;

            if (solidVertCursor + cutoutVertCursor == 0) {
                res.localMinX = res.localMinY = res.localMinZ = 0.0f;
                res.localMaxX = res.localMaxY = res.localMaxZ = 0.0f;
            }

            int stride = res.vertexStride;
            s.ensureSolidOut(solidVertCursor * stride);
            s.ensureCutoutOut(cutoutVertCursor * stride);
            res.solidBuffer = s.solidOut;
            res.cutoutBuffer = s.cutoutOut;

            // Pass 2: pack vertices directly into bucketed output buffers.
            for (int q = 0; q < solidQuads; q++) {
                int bucket = s.solidQuadBucket[q] & 0x07;
                int dstVert = s.solidCursor[bucket];
                s.solidCursor[bucket] = dstVert + 4;
                GpuTerrainVertexPackMath.packQuad(solidVb, solidBase + (q << 2) * MC_BLOCK_STRIDE,
                        s.solidOut, dstVert * stride, use20ByteVerts);
            }
            for (int q = 0; q < cutoutQuads; q++) {
                int dest = s.cutoutQuadDest[q] & 0xFF;
                int bucket = dest & 0x07;
                boolean downgraded = (dest & 0x80) != 0;
                if (downgraded) {
                    int dstVert = s.solidCursor[bucket];
                    s.solidCursor[bucket] = dstVert + 4;
                    GpuTerrainVertexPackMath.packQuad(cutoutVb, cutoutBase + (q << 2) * MC_BLOCK_STRIDE,
                            s.solidOut, dstVert * stride, use20ByteVerts);
                } else {
                    int dstVert = s.cutoutCursor[bucket];
                    s.cutoutCursor[bucket] = dstVert + 4;
                    GpuTerrainVertexPackMath.packQuad(cutoutVb, cutoutBase + (q << 2) * MC_BLOCK_STRIDE,
                            s.cutoutOut, dstVert * stride, use20ByteVerts);
                }
            }

            if ((solidVertCursor > 0 || cutoutVertCursor > 0)
                    && Dx12Config.getInstance().isNearestPlaneQuadSort()) {
                NearestPlaneOrder.sortResult(res);
            }

            return res;
        } finally {
            if (solidVb != null && oldSolidOrder != null) {
                solidVb.order(oldSolidOrder);
            }
            if (cutoutVb != null && oldCutoutOrder != null) {
                cutoutVb.order(oldCutoutOrder);
            }
        }
    }

    static GpuTerrainVertexPacker.TranslucentPackResult packTranslucent(
            GpuTerrainVertexPackScratch s,
            ByteBuffer translucentVb, int translucentVertCount, boolean use20ByteVerts) {
        if (translucentVertCount < 0 || (translucentVertCount & 3) != 0) {
            return null;
        }
        if (translucentVertCount > 0 && (translucentVb == null || translucentVb.remaining() < translucentVertCount * MC_BLOCK_STRIDE)) {
            return null;
        }

        GpuTerrainVertexPacker.TranslucentPackResult res = s.translucentResult;
        res.reset(use20ByteVerts);

        if (translucentVertCount == 0) {
            return res;
        }

        int quadCount = translucentVertCount >>> 2;
        ByteOrder oldOrder = translucentVb.order();
        translucentVb.order(ByteOrder.LITTLE_ENDIAN);
        int base = translucentVb.position();

        try {
            // Pass 1: validate every vertex (bounds + finite UV).
            for (int vIdx = 0; vIdx < translucentVertCount; vIdx++) {
                int vOff = base + vIdx * MC_BLOCK_STRIDE;
                float x = translucentVb.getFloat(vOff);
                float y = translucentVb.getFloat(vOff + 4);
                float z = translucentVb.getFloat(vOff + 8);
                if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)
                        || x < GpuTerrainVertexPackMath.POS_MIN || x > GpuTerrainVertexPackMath.POS_MAX
                        || y < GpuTerrainVertexPackMath.POS_MIN || y > GpuTerrainVertexPackMath.POS_MAX
                        || z < GpuTerrainVertexPackMath.POS_MIN || z > GpuTerrainVertexPackMath.POS_MAX) {
                    return null;
                }
                float u = translucentVb.getFloat(vOff + 16);
                float vv = translucentVb.getFloat(vOff + 20);
                if (!Float.isFinite(u) || !Float.isFinite(vv)) {
                    return null;
                }
                if (!use20ByteVerts && (u < 0.0f || u > 1.0f || vv < 0.0f || vv > 1.0f)) {
                    return null;
                }
                if (x < res.localMinX) res.localMinX = x;
                if (y < res.localMinY) res.localMinY = y;
                if (z < res.localMinZ) res.localMinZ = z;
                if (x > res.localMaxX) res.localMaxX = x;
                if (y > res.localMaxY) res.localMaxY = y;
                if (z > res.localMaxZ) res.localMaxZ = z;
            }

            // Pass 2: pack sequentially in MC's exact CPU quad order.
            int stride = res.vertexStride;
            int bytesNeeded = translucentVertCount * stride;
            s.ensureTranslucentOut(bytesNeeded);
            for (int q = 0; q < quadCount; q++) {
                int qVert = q << 2;
                GpuTerrainVertexPackMath.packQuad(translucentVb, base + qVert * MC_BLOCK_STRIDE,
                        s.translucentOut, qVert * stride, use20ByteVerts);
            }
            res.translucentBuffer = s.translucentOut;
            res.translucentVertexCount = translucentVertCount;
            res.translucentQuadCount = quadCount;
            return res;
        } finally {
            translucentVb.order(oldOrder);
        }
    }
}
