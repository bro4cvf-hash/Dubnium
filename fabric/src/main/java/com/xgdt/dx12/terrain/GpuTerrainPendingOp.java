package com.xgdt.dx12.terrain;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pooled pending upload or removal operation queued from chunk compiler threads
 * for render-thread commit inside {@link GpuTerrainManager}.
 */
final class GpuTerrainPendingOp {
    final boolean isRemove;
    GpuTerrainPendingOp prev;
    GpuTerrainPendingOp next;
    long sectionNode;
    int secX, secY, secZ;
    boolean hasTranslucent;
    boolean isFullCube;
    int solidVertCount;
    int cutoutVertCount;
    int translucentVertCount;
    int solidBucketMask;
    int cutoutBucketMask;
    final int[] solidBucketOffsets;
    final int[] solidBucketQuads;
    final int[] cutoutBucketOffsets;
    final int[] cutoutBucketQuads;
    float localMinX, localMinY, localMinZ;
    float localMaxX, localMaxY, localMaxZ;
    int stride;
    ByteBuffer payload;

    GpuTerrainPendingOp(boolean isRemove, long sectionNode) {
        this.isRemove = isRemove;
        this.sectionNode = sectionNode;
        if (isRemove) {
            this.solidBucketOffsets = null;
            this.solidBucketQuads = null;
            this.cutoutBucketOffsets = null;
            this.cutoutBucketQuads = null;
        } else {
            this.solidBucketOffsets = new int[GpuTerrainVertexPacker.BUCKET_COUNT];
            this.solidBucketQuads = new int[GpuTerrainVertexPacker.BUCKET_COUNT];
            this.cutoutBucketOffsets = new int[GpuTerrainVertexPacker.BUCKET_COUNT];
            this.cutoutBucketQuads = new int[GpuTerrainVertexPacker.BUCKET_COUNT];
        }
    }

    void ensurePayloadCapacity(int bytesNeeded) {
        if (this.payload == null || this.payload.capacity() < bytesNeeded) {
            int cap = this.payload != null
                    ? Math.max(this.payload.capacity(), GpuTerrainConstants.MIN_POOLED_PAYLOAD_BYTES)
                    : GpuTerrainConstants.MIN_POOLED_PAYLOAD_BYTES;
            while (cap < bytesNeeded) {
                cap = Math.max(cap * 2, bytesNeeded);
            }
            this.payload = ByteBuffer.allocateDirect(cap).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    void populateUpload(
            long sectionNode, int secX, int secY, int secZ,
            boolean hasTranslucent, boolean isFullCube,
            int solidVertCount, int cutoutVertCount, int translucentVertCount,
            int solidBucketMask, int cutoutBucketMask,
            int[] srcSolidOffsets, int[] srcSolidQuads,
            int[] srcCutoutOffsets, int[] srcCutoutQuads,
            float localMinX, float localMinY, float localMinZ,
            float localMaxX, float localMaxY, float localMaxZ,
            int stride) {
        this.sectionNode = sectionNode;
        this.secX = secX;
        this.secY = secY;
        this.secZ = secZ;
        this.hasTranslucent = hasTranslucent;
        this.isFullCube = isFullCube;
        this.solidVertCount = solidVertCount;
        this.cutoutVertCount = cutoutVertCount;
        this.translucentVertCount = translucentVertCount;
        this.solidBucketMask = solidBucketMask;
        this.cutoutBucketMask = cutoutBucketMask;
        System.arraycopy(srcSolidOffsets, 0, this.solidBucketOffsets, 0, GpuTerrainVertexPacker.BUCKET_COUNT);
        System.arraycopy(srcSolidQuads, 0, this.solidBucketQuads, 0, GpuTerrainVertexPacker.BUCKET_COUNT);
        System.arraycopy(srcCutoutOffsets, 0, this.cutoutBucketOffsets, 0, GpuTerrainVertexPacker.BUCKET_COUNT);
        System.arraycopy(srcCutoutQuads, 0, this.cutoutBucketQuads, 0, GpuTerrainVertexPacker.BUCKET_COUNT);
        this.localMinX = localMinX;
        this.localMinY = localMinY;
        this.localMinZ = localMinZ;
        this.localMaxX = localMaxX;
        this.localMaxY = localMaxY;
        this.localMaxZ = localMaxZ;
        this.stride = stride;
    }

    void populateFromDirectBuilder(
            long sectionNode, int secX, int secY, int secZ,
            DirectTerrainMesher.DirectSectionBuilder builder,
            int solidVertCount, int cutoutVertCount, int translucentVertCount) {
        this.sectionNode = sectionNode;
        this.secX = secX;
        this.secY = secY;
        this.secZ = secZ;
        this.hasTranslucent = translucentVertCount > 0;
        this.isFullCube = false;
        this.solidVertCount = solidVertCount;
        this.cutoutVertCount = cutoutVertCount;
        this.translucentVertCount = translucentVertCount;
        this.solidBucketMask = builder.getSolidBucketMask();
        this.cutoutBucketMask = builder.getCutoutBucketMask();
        builder.fillSolidBucketOffsets(this.solidBucketOffsets);
        builder.fillCutoutBucketOffsets(this.cutoutBucketOffsets);
        for (int b = 0; b < GpuTerrainVertexPacker.BUCKET_COUNT; b++) {
            this.solidBucketQuads[b] = builder.getSolidBucketQuadCount(b);
            this.cutoutBucketQuads[b] = builder.getCutoutBucketQuadCount(b);
        }
        this.localMinX = builder.getLocalMinX();
        this.localMinY = builder.getLocalMinY();
        this.localMinZ = builder.getLocalMinZ();
        this.localMaxX = builder.getLocalMaxX();
        this.localMaxY = builder.getLocalMaxY();
        this.localMaxZ = builder.getLocalMaxZ();
        this.stride = builder.getVertexStride();
    }

    static GpuTerrainPendingOp remove(long sectionNode) {
        return new GpuTerrainPendingOp(true, sectionNode);
    }
}
