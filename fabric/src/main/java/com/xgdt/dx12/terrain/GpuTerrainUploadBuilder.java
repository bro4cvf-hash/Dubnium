package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12RenderProf;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;

/**
 * Thread-safe section packing and enqueue helpers for {@link GpuTerrainManager}.
 */
final class GpuTerrainUploadBuilder {
    private GpuTerrainUploadBuilder() {}

    static int uploadSectionMask(
            GpuTerrainManager mgr,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            long sectionNode,
            int secX, int secY, int secZ,
            ByteBuffer solidVb, int solidVertCount,
            ByteBuffer cutoutVb, int cutoutVertCount,
            boolean hasTranslucent,
            ByteBuffer translucentVb, int translucentVertCount) {
        if (!GpuTerrainConfig.shouldUploadGpuTerrain()) {
            return 0;
        }
        int effectiveTranslucentVertCount =
                (GpuTerrainConfig.isWaterEnabled() && translucentVb != null && translucentVertCount > 0)
                        ? translucentVertCount : 0;
        if (solidVertCount == 0 && cutoutVertCount == 0 && effectiveTranslucentVertCount == 0) {
            mgr.removeSection(sectionNode);
            return GpuTerrainConstants.UPLOAD_OPAQUE;
        }

        boolean use20B = state.initialized ? state.use20ByteVerts : GpuTerrainConfig.use20ByteVerts();
        GpuTerrainVertexPacker.PackResult packed = GpuTerrainVertexPacker.pack(
                solidVb, solidVertCount, cutoutVb, cutoutVertCount, use20B);
        if (packed == null) {
            // Bounds/format fallback: ensure any stale GPU entry for this section is removed.
            mgr.removeSection(sectionNode);
            return 0;
        }

        GpuTerrainVertexPacker.TranslucentPackResult tPacked = null;
        if (effectiveTranslucentVertCount > 0) {
            tPacked = GpuTerrainVertexPacker.packTranslucent(translucentVb, effectiveTranslucentVertCount, use20B);
            if (tPacked == null) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_TRANSLUCENT, 0, 1, 0L);
            }
        }
        int packedTranslucentVerts = tPacked != null ? tPacked.translucentVertexCount : 0;

        if (packed.solidVertexCount == 0 && packed.cutoutVertexCount == 0 && packedTranslucentVerts == 0) {
            mgr.removeSection(sectionNode);
            return GpuTerrainConstants.UPLOAD_OPAQUE;
        }

        int stride = packed.vertexStride;
        int solidBytes = packed.solidVertexCount * stride;
        int cutoutBytes = packed.cutoutVertexCount * stride;
        int translucentBytes = packedTranslucentVerts * stride;
        int totalBytes = solidBytes + cutoutBytes + translucentBytes;
        GpuTerrainPendingOp op = queue.acquirePooledOp();
        op.ensurePayloadCapacity(totalBytes);
        ByteBuffer payload = op.payload;
        payload.clear();
        if (solidBytes > 0) {
            ByteBuffer sBuf = packed.solidBuffer;
            sBuf.position(0).limit(solidBytes);
            payload.put(sBuf);
        }
        if (cutoutBytes > 0) {
            ByteBuffer cBuf = packed.cutoutBuffer;
            cBuf.position(0).limit(cutoutBytes);
            payload.put(cBuf);
        }
        if (translucentBytes > 0) {
            ByteBuffer tBuf = tPacked.translucentBuffer;
            tBuf.position(0).limit(translucentBytes);
            payload.put(tBuf);
        }
        payload.flip();

        float minX, minY, minZ, maxX, maxY, maxZ;
        boolean hasOpaque = packed.solidVertexCount + packed.cutoutVertexCount > 0;
        boolean hasTrans = tPacked != null && packedTranslucentVerts > 0;
        if (hasOpaque && hasTrans) {
            minX = Math.min(packed.localMinX, tPacked.localMinX);
            minY = Math.min(packed.localMinY, tPacked.localMinY);
            minZ = Math.min(packed.localMinZ, tPacked.localMinZ);
            maxX = Math.max(packed.localMaxX, tPacked.localMaxX);
            maxY = Math.max(packed.localMaxY, tPacked.localMaxY);
            maxZ = Math.max(packed.localMaxZ, tPacked.localMaxZ);
        } else if (hasTrans) {
            minX = tPacked.localMinX;
            minY = tPacked.localMinY;
            minZ = tPacked.localMinZ;
            maxX = tPacked.localMaxX;
            maxY = tPacked.localMaxY;
            maxZ = tPacked.localMaxZ;
        } else {
            minX = packed.localMinX;
            minY = packed.localMinY;
            minZ = packed.localMinZ;
            maxX = packed.localMaxX;
            maxY = packed.localMaxY;
            maxZ = packed.localMaxZ;
        }

        op.populateUpload(
                sectionNode, secX, secY, secZ,
                hasTranslucent || packedTranslucentVerts > 0, false,
                packed.solidVertexCount, packed.cutoutVertexCount, packedTranslucentVerts,
                packed.solidBucketMask, packed.cutoutBucketMask,
                packed.solidBucketOffsetVerts, packed.solidBucketQuadCounts,
                packed.cutoutBucketOffsetVerts, packed.cutoutBucketQuadCounts,
                minX, minY, minZ,
                maxX, maxY, maxZ,
                stride);

        queue.pendingOps.add(op);
        int uploadMask = 0;
        if (hasOpaque) {
            uploadMask |= GpuTerrainConstants.UPLOAD_OPAQUE;
        }
        if (hasTrans) {
            uploadMask |= GpuTerrainConstants.UPLOAD_TRANSLUCENT;
        }
        return uploadMask;
    }

    static boolean uploadDirectSection(
            GpuTerrainManager mgr,
            GpuTerrainUploadQueue queue,
            long sectionNode,
            int secX, int secY, int secZ,
            DirectTerrainMesher.DirectSectionBuilder builder) {
        if (!GpuTerrainConfig.shouldUploadGpuTerrain() || builder == null || builder.isOverflowOrInvalid()) {
            return false;
        }
        boolean expected20B = mgr.isUse20ByteVerts();
        if (builder.isUse20ByteVerts() != expected20B) {
            return false;
        }
        int solidVerts = builder.getSolidVertexCount();
        int cutoutVerts = builder.getCutoutVertexCount();
        int translucentVerts = builder.getTranslucentVertexCount();
        if (translucentVerts > 0 && !GpuTerrainConfig.isWaterEnabled()) {
            return false;
        }
        if (solidVerts == 0 && cutoutVerts == 0 && translucentVerts == 0) {
            mgr.removeSection(sectionNode);
            return true;
        }

        int stride = builder.getVertexStride();
        int solidBytes = solidVerts * stride;
        int cutoutBytes = cutoutVerts * stride;
        int translucentBytes = translucentVerts * stride;
        int totalBytes = solidBytes + cutoutBytes + translucentBytes;

        GpuTerrainPendingOp op = queue.acquirePooledOp();
        op.ensurePayloadCapacity(totalBytes);
        ByteBuffer payload = op.payload;
        payload.clear();
        MemorySegment dst = MemorySegment.ofBuffer(payload);
        long cursor = 0L;
        if (solidBytes > 0) {
            cursor += builder.emitSolid(dst, cursor);
        }
        if (cutoutBytes > 0) {
            cursor += builder.emitCutout(dst, cursor);
        }
        if (translucentBytes > 0) {
            cursor += builder.emitTranslucent(dst, cursor);
        }
        payload.position(0).limit((int) cursor);

        op.populateFromDirectBuilder(sectionNode, secX, secY, secZ, builder, solidVerts, cutoutVerts, translucentVerts);
        queue.pendingOps.add(op);
        return true;
    }
}
