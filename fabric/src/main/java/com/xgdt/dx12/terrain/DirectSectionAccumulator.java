package com.xgdt.dx12.terrain;

import java.lang.foreign.MemorySegment;

/**
 * Core pure-Java quad accumulator backing {@link DirectTerrainMesher.DirectSectionBuilder}.
 */
final class DirectSectionAccumulator {
    private static final int BUCKET_COUNT = DirectTerrainPackMath.BUCKET_COUNT;
    private static final int PACKED_STRIDE_16 = DirectTerrainPackMath.PACKED_STRIDE_16;
    private static final int PACKED_STRIDE_20 = DirectTerrainPackMath.PACKED_STRIDE_20;
    private static final int INITIAL_BUCKET_CAP_INTS = 256; // 16B stride: 4 quads

    private final int[][] solidBuckets = new int[BUCKET_COUNT][];
    private final int[] solidBucketQuads = new int[BUCKET_COUNT];
    private final int[][] cutoutBuckets = new int[BUCKET_COUNT][];
    private final int[] cutoutBucketQuads = new int[BUCKET_COUNT];

    private int[] translucentData = new int[INITIAL_BUCKET_CAP_INTS];
    private int translucentQuads;

    private boolean use20ByteVerts;
    private int vertexStride = PACKED_STRIDE_16;
    private int quadInts = PACKED_STRIDE_16; // (stride * 4) / 4
    private boolean allowMaterialDowngrade = true;
    private boolean overflowOrInvalid;
    private int downgradedQuadCount;

    private float localMinX = Float.POSITIVE_INFINITY;
    private float localMinY = Float.POSITIVE_INFINITY;
    private float localMinZ = Float.POSITIVE_INFINITY;
    private float localMaxX = Float.NEGATIVE_INFINITY;
    private float localMaxY = Float.NEGATIVE_INFINITY;
    private float localMaxZ = Float.NEGATIVE_INFINITY;

    DirectSectionAccumulator() {
        for (int b = 0; b < BUCKET_COUNT; b++) {
            solidBuckets[b] = new int[INITIAL_BUCKET_CAP_INTS];
            cutoutBuckets[b] = new int[INITIAL_BUCKET_CAP_INTS];
        }
    }

    void reset(boolean use20ByteVerts, boolean allowMaterialDowngrade) {
        this.use20ByteVerts = use20ByteVerts;
        this.vertexStride = use20ByteVerts ? PACKED_STRIDE_20 : PACKED_STRIDE_16;
        this.quadInts = this.vertexStride; // 4 verts * (stride / 4 ints) = stride ints
        this.allowMaterialDowngrade = allowMaterialDowngrade;
        this.overflowOrInvalid = false;
        this.downgradedQuadCount = 0;
        this.translucentQuads = 0;
        for (int b = 0; b < BUCKET_COUNT; b++) {
            this.solidBucketQuads[b] = 0;
            this.cutoutBucketQuads[b] = 0;
        }
        this.localMinX = Float.POSITIVE_INFINITY;
        this.localMinY = Float.POSITIVE_INFINITY;
        this.localMinZ = Float.POSITIVE_INFINITY;
        this.localMaxX = Float.NEGATIVE_INFINITY;
        this.localMaxY = Float.NEGATIVE_INFINITY;
        this.localMaxZ = Float.NEGATIVE_INFINITY;
    }

    boolean pushQuad(
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3,
            int color0, int color1, int color2, int color3,
            float u0, float v0, float u1, float v1,
            float u2, float v2, float u3, float v3,
            int light0, int light1, int light2, int light3,
            int cardinalDirOrNeg1,
            boolean cutout,
            boolean translucent,
            boolean animated) {
        if (overflowOrInvalid) {
            return false;
        }
        if (!validateVertex(x0, y0, z0, u0, v0)
                || !validateVertex(x1, y1, z1, u1, v1)
                || !validateVertex(x2, y2, z2, u2, v2)
                || !validateVertex(x3, y3, z3, u3, v3)) {
            overflowOrInvalid = true;
            return false;
        }

        expandAabb(x0, y0, z0);
        expandAabb(x1, y1, z1);
        expandAabb(x2, y2, z2);
        expandAabb(x3, y3, z3);

        int[] dst;
        int dstIntOff;
        if (translucent) {
            int needed = (translucentQuads + 1) * quadInts;
            if (translucentData.length < needed) {
                translucentData = DirectTerrainPackMath.growIntArray(translucentData, needed);
            }
            dst = translucentData;
            dstIntOff = translucentQuads * quadInts;
            translucentQuads++;
        } else {
            int bucket = (cardinalDirOrNeg1 >= 0 && cardinalDirOrNeg1 < 6)
                    ? cardinalDirOrNeg1
                    : DirectTerrainPackMath.classifyNormalBucket(x0, y0, z0, x1, y1, z1, x2, y2, z2);

            boolean toCutout = cutout;
            if (cutout && allowMaterialDowngrade && !animated && GpuTerrainMaterialClassifier.hasData()) {
                float uMin = Math.min(Math.min(u0, u1), Math.min(u2, u3));
                float vMin = Math.min(Math.min(v0, v1), Math.min(v2, v3));
                float uMax = Math.max(Math.max(u0, u1), Math.max(u2, u3));
                float vMax = Math.max(Math.max(v0, v1), Math.max(v2, v3));
                if (GpuTerrainMaterialClassifier.isQuadOpaque(uMin, vMin, uMax, vMax)) {
                    toCutout = false;
                    downgradedQuadCount++;
                }
            }

            if (toCutout) {
                int qIdx = cutoutBucketQuads[bucket];
                int needed = (qIdx + 1) * quadInts;
                if (cutoutBuckets[bucket].length < needed) {
                    cutoutBuckets[bucket] = DirectTerrainPackMath.growIntArray(cutoutBuckets[bucket], needed);
                }
                dst = cutoutBuckets[bucket];
                dstIntOff = qIdx * quadInts;
                cutoutBucketQuads[bucket] = qIdx + 1;
            } else {
                int qIdx = solidBucketQuads[bucket];
                int needed = (qIdx + 1) * quadInts;
                if (solidBuckets[bucket].length < needed) {
                    solidBuckets[bucket] = DirectTerrainPackMath.growIntArray(solidBuckets[bucket], needed);
                }
                dst = solidBuckets[bucket];
                dstIntOff = qIdx * quadInts;
                solidBucketQuads[bucket] = qIdx + 1;
            }
        }

        int vertInts = use20ByteVerts ? 5 : 4;
        DirectTerrainPackMath.writePackedVertex(dst, dstIntOff, x0, y0, z0, color0, u0, v0, light0, use20ByteVerts);
        DirectTerrainPackMath.writePackedVertex(dst, dstIntOff + vertInts, x1, y1, z1, color1, u1, v1, light1, use20ByteVerts);
        DirectTerrainPackMath.writePackedVertex(dst, dstIntOff + (vertInts << 1), x2, y2, z2, color2, u2, v2, light2, use20ByteVerts);
        DirectTerrainPackMath.writePackedVertex(dst, dstIntOff + vertInts * 3, x3, y3, z3, color3, u3, v3, light3, use20ByteVerts);
        return true;
    }

    boolean isOverflowOrInvalid() { return overflowOrInvalid; }
    boolean isUse20ByteVerts() { return use20ByteVerts; }
    int getVertexStride() { return vertexStride; }
    int getDowngradedQuadCount() { return downgradedQuadCount; }
    int getTranslucentQuadCount() { return translucentQuads; }
    int getTranslucentVertexCount() { return translucentQuads << 2; }
    int getSolidBucketQuadCount(int bucket) { return solidBucketQuads[bucket]; }
    int getCutoutBucketQuadCount(int bucket) { return cutoutBucketQuads[bucket]; }
    int getSolidByteSize() { return getSolidVertexCount() * vertexStride; }
    int getCutoutByteSize() { return getCutoutVertexCount() * vertexStride; }
    int getTranslucentByteSize() { return getTranslucentVertexCount() * vertexStride; }
    int getSolidVertexCount() { return getSolidQuadCount() << 2; }
    int getCutoutVertexCount() { return getCutoutQuadCount() << 2; }

    int getSolidQuadCount() {
        int sum = 0;
        for (int b = 0; b < BUCKET_COUNT; b++) sum += solidBucketQuads[b];
        return sum;
    }

    int getCutoutQuadCount() {
        int sum = 0;
        for (int b = 0; b < BUCKET_COUNT; b++) sum += cutoutBucketQuads[b];
        return sum;
    }

    int getSolidBucketMask() {
        int mask = 0;
        for (int b = 0; b < BUCKET_COUNT; b++) {
            if (solidBucketQuads[b] > 0) mask |= (1 << b);
        }
        return mask;
    }

    int getCutoutBucketMask() {
        int mask = 0;
        for (int b = 0; b < BUCKET_COUNT; b++) {
            if (cutoutBucketQuads[b] > 0) mask |= (1 << b);
        }
        return mask;
    }

    float getLocalMinX() { return hasAnyVertex() ? localMinX : 0.0f; }
    float getLocalMinY() { return hasAnyVertex() ? localMinY : 0.0f; }
    float getLocalMinZ() { return hasAnyVertex() ? localMinZ : 0.0f; }
    float getLocalMaxX() { return hasAnyVertex() ? localMaxX : 0.0f; }
    float getLocalMaxY() { return hasAnyVertex() ? localMaxY : 0.0f; }
    float getLocalMaxZ() { return hasAnyVertex() ? localMaxZ : 0.0f; }

    private boolean hasAnyVertex() {
        return getSolidQuadCount() + getCutoutQuadCount() + translucentQuads > 0;
    }

    int emitSolid(MemorySegment dst, long dstByteOffset) {
        return emitBuckets(solidBuckets, solidBucketQuads, dst, dstByteOffset);
    }

    int emitCutout(MemorySegment dst, long dstByteOffset) {
        return emitBuckets(cutoutBuckets, cutoutBucketQuads, dst, dstByteOffset);
    }

    int emitTranslucent(MemorySegment dst, long dstByteOffset) {
        int ints = translucentQuads * quadInts;
        if (ints == 0) {
            return 0;
        }
        TranslucentQuadSorter.sortBackToFrontInts(translucentData, translucentQuads, vertexStride);
        MemorySegment.copy(translucentData, 0, dst, DirectTerrainPackMath.LE_INT, dstByteOffset, ints);
        return ints << 2;
    }

    void fillSolidBucketOffsets(int[] outOffsets7) {
        fillOffsets(solidBucketQuads, outOffsets7);
    }

    void fillCutoutBucketOffsets(int[] outOffsets7) {
        fillOffsets(cutoutBucketQuads, outOffsets7);
    }

    private static void fillOffsets(int[] quadCounts, int[] outOffsets7) {
        int cursor = 0;
        for (int b = 0; b < BUCKET_COUNT; b++) {
            outOffsets7[b] = cursor;
            cursor += quadCounts[b] << 2;
        }
    }

    private int emitBuckets(int[][] buckets, int[] quadCounts, MemorySegment dst, long dstByteOffset) {
        long cursor = dstByteOffset;
        for (int b = 0; b < BUCKET_COUNT; b++) {
            int ints = quadCounts[b] * quadInts;
            if (ints > 0) {
                MemorySegment.copy(buckets[b], 0, dst, DirectTerrainPackMath.LE_INT, cursor, ints);
                cursor += (long) ints << 2;
            }
        }
        return (int) (cursor - dstByteOffset);
    }

    private boolean validateVertex(float x, float y, float z, float u, float v) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)
                || x < DirectTerrainPackMath.POS_MIN || x > DirectTerrainPackMath.POS_MAX
                || y < DirectTerrainPackMath.POS_MIN || y > DirectTerrainPackMath.POS_MAX
                || z < DirectTerrainPackMath.POS_MIN || z > DirectTerrainPackMath.POS_MAX) {
            return false;
        }
        if (!Float.isFinite(u) || !Float.isFinite(v)) {
            return false;
        }
        if (!use20ByteVerts && (u < 0.0f || u > 1.0f || v < 0.0f || v > 1.0f)) {
            return false;
        }
        return true;
    }

    private void expandAabb(float x, float y, float z) {
        if (x < localMinX) localMinX = x;
        if (y < localMinY) localMinY = y;
        if (z < localMinZ) localMinZ = z;
        if (x > localMaxX) localMaxX = x;
        if (y > localMaxY) localMaxY = y;
        if (z > localMaxZ) localMaxZ = z;
    }
}
