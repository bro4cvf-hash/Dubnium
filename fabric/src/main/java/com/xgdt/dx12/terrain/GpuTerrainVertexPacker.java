package com.xgdt.dx12.terrain;

import com.xgdt.dx12.config.Dx12Config;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Packs MC 26.2 {@code DefaultVertexFormat.BLOCK} (28B/vert) section geometry
 * into compact 16B or 20B vertices bucketed by cardinal face normal.
 *
 * <p>MC 26.2 {@code BLOCK} layout (verified via {@code javap}):
 * <ul>
 *   <li>offset  0: {@code Position} ({@code RGB32_FLOAT}, 12B)</li>
 *   <li>offset 12: {@code Color}    ({@code RGBA8_UNORM},  4B)</li>
 *   <li>offset 16: {@code UV0}      ({@code RG32_FLOAT},   8B)</li>
 *   <li>offset 24: {@code UV2}      ({@code RG16_SINT},    4B)</li>
 * </ul>
 *
 * <p>Buckets: {@code 0:+X, 1:-X, 2:+Y, 3:-Y, 4:+Z, 5:-Z, 6:unoriented}.
 *
 * <p>All packing uses thread-local reusable off-heap {@link ByteBuffer} scratch
 * so chunk compiler worker threads can pack safely with zero steady-state allocations.
 */
public final class GpuTerrainVertexPacker {
    public static final int MC_BLOCK_STRIDE = 28;
    public static final int PACKED_STRIDE_16 = 16;
    public static final int PACKED_STRIDE_20 = 20;
    public static final int BUCKET_COUNT = 7;

    private static final float POS_OFFSET = 16.0f;
    private static final float POS_MIN = -16.0f;
    private static final float POS_MAX = 47.99f;
    private static final float POS_SCALE = 1024.0f;
    private static final float NORMAL_AXIS_THRESHOLD = 0.99f;
    private static final float NORMAL_AXIS_THRESHOLD_SQ = NORMAL_AXIS_THRESHOLD * NORMAL_AXIS_THRESHOLD;
    private static final float NORMAL_EPSILON_SQ = 1e-12f;

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private GpuTerrainVertexPacker() {}

    /**
     * Reusable packing output owned by the calling thread's {@link Scratch}.
     * Valid until the next call to {@link #pack} on the same thread.
     */
    public static final class PackResult {
        public ByteBuffer solidBuffer;
        public int solidVertexCount;
        public int solidBucketMask;
        public final int[] solidBucketOffsetVerts = new int[BUCKET_COUNT];
        public final int[] solidBucketQuadCounts = new int[BUCKET_COUNT];

        public ByteBuffer cutoutBuffer;
        public int cutoutVertexCount;
        public int cutoutBucketMask;
        public final int[] cutoutBucketOffsetVerts = new int[BUCKET_COUNT];
        public final int[] cutoutBucketQuadCounts = new int[BUCKET_COUNT];

        public float localMinX, localMinY, localMinZ;
        public float localMaxX, localMaxY, localMaxZ;
        public int vertexStride;
        public boolean use20ByteVerts;
        public int downgradedQuadCount;

        void reset(boolean use20ByteVerts) {
            this.use20ByteVerts = use20ByteVerts;
            this.vertexStride = use20ByteVerts ? PACKED_STRIDE_20 : PACKED_STRIDE_16;
            this.solidVertexCount = 0;
            this.cutoutVertexCount = 0;
            this.solidBucketMask = 0;
            this.cutoutBucketMask = 0;
            this.downgradedQuadCount = 0;
            for (int i = 0; i < BUCKET_COUNT; i++) {
                solidBucketOffsetVerts[i] = 0;
                solidBucketQuadCounts[i] = 0;
                cutoutBucketOffsetVerts[i] = 0;
                cutoutBucketQuadCounts[i] = 0;
            }
            this.localMinX = Float.POSITIVE_INFINITY;
            this.localMinY = Float.POSITIVE_INFINITY;
            this.localMinZ = Float.POSITIVE_INFINITY;
            this.localMaxX = Float.NEGATIVE_INFINITY;
            this.localMaxY = Float.NEGATIVE_INFINITY;
            this.localMaxZ = Float.NEGATIVE_INFINITY;
        }
    }

    /**
     * Reusable translucent packing output owned by the calling thread's {@link Scratch}.
     * Quads preserve MC's exact CPU sort order (no normal re-bucketing).
     * Valid until the next call to {@link #packTranslucent} on the same thread.
     */
    public static final class TranslucentPackResult {
        public ByteBuffer translucentBuffer;
        public int translucentVertexCount;
        public int translucentQuadCount;
        public float localMinX, localMinY, localMinZ;
        public float localMaxX, localMaxY, localMaxZ;
        public int vertexStride;
        public boolean use20ByteVerts;

        void reset(boolean use20ByteVerts) {
            this.use20ByteVerts = use20ByteVerts;
            this.vertexStride = use20ByteVerts ? PACKED_STRIDE_20 : PACKED_STRIDE_16;
            this.translucentVertexCount = 0;
            this.translucentQuadCount = 0;
            this.localMinX = Float.POSITIVE_INFINITY;
            this.localMinY = Float.POSITIVE_INFINITY;
            this.localMinZ = Float.POSITIVE_INFINITY;
            this.localMaxX = Float.NEGATIVE_INFINITY;
            this.localMaxY = Float.NEGATIVE_INFINITY;
            this.localMaxZ = Float.NEGATIVE_INFINITY;
            this.translucentBuffer = null;
        }
    }

    private static final class Scratch {
        final PackResult result = new PackResult();
        final TranslucentPackResult translucentResult = new TranslucentPackResult();
        ByteBuffer solidOut = allocateDirectLE(64 * 1024);
        ByteBuffer cutoutOut = allocateDirectLE(32 * 1024);
        ByteBuffer translucentOut = allocateDirectLE(32 * 1024);
        byte[] solidQuadBucket = new byte[4096];
        byte[] cutoutQuadDest = new byte[4096]; // bit 7 = downgraded to SOLID, bits 0..2 = bucket
        final int[] solidCursor = new int[BUCKET_COUNT];
        final int[] cutoutCursor = new int[BUCKET_COUNT];

        void ensureSolidOut(int bytesNeeded) {
            if (solidOut.capacity() < bytesNeeded) {
                solidOut = allocateDirectLE(growCapacity(solidOut.capacity(), bytesNeeded));
            }
            solidOut.clear();
            solidOut.limit(bytesNeeded);
        }

        void ensureCutoutOut(int bytesNeeded) {
            if (cutoutOut.capacity() < bytesNeeded) {
                cutoutOut = allocateDirectLE(growCapacity(cutoutOut.capacity(), bytesNeeded));
            }
            cutoutOut.clear();
            cutoutOut.limit(bytesNeeded);
        }

        void ensureTranslucentOut(int bytesNeeded) {
            if (translucentOut.capacity() < bytesNeeded) {
                translucentOut = allocateDirectLE(growCapacity(translucentOut.capacity(), bytesNeeded));
            }
            translucentOut.clear();
            translucentOut.limit(bytesNeeded);
        }

        void ensureSolidQuads(int quads) {
            if (solidQuadBucket.length < quads) {
                solidQuadBucket = new byte[growCapacity(solidQuadBucket.length, quads)];
            }
        }

        void ensureCutoutQuads(int quads) {
            if (cutoutQuadDest.length < quads) {
                cutoutQuadDest = new byte[growCapacity(cutoutQuadDest.length, quads)];
            }
        }

        private static int growCapacity(int current, int needed) {
            int next = Math.max(current, 64);
            while (next < needed) {
                next = Math.max(next * 2, needed);
            }
            return next;
        }

        private static ByteBuffer allocateDirectLE(int bytes) {
            return ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    /**
     * Packs {@code solidVb} and optional {@code cutoutVb} (MC 26.2 28B {@code BLOCK} format)
     * into the calling thread's reusable {@link PackResult}.
     *
     * @return the populated {@link PackResult}, or {@code null} if any vertex fails bounds
     *         validation (caller must fall back to the vanilla uber buffer for zero visual loss).
     */
    public static PackResult pack(
            ByteBuffer solidVb, int solidVertCount,
            ByteBuffer cutoutVb, int cutoutVertCount,
            boolean use20ByteVerts) {
        return pack(solidVb, solidVertCount, cutoutVb, cutoutVertCount,
                use20ByteVerts, GpuTerrainConfig.isMaterialDowngradeEnabled());
    }

    /**
     * Same as {@link #pack(ByteBuffer, int, ByteBuffer, int, boolean)} with explicit
     * cutout-to-solid material downgrade control.
     */
    public static PackResult pack(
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

        Scratch s = SCRATCH.get();
        PackResult res = s.result;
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
            if (!classifyAndValidate(solidVb, solidBase, solidQuads, false,
                    use20ByteVerts, false, s.solidQuadBucket, res)) {
                return null;
            }
            if (!classifyAndValidate(cutoutVb, cutoutBase, cutoutQuads, true,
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
                packQuad(solidVb, solidBase + (q << 2) * MC_BLOCK_STRIDE,
                        s.solidOut, dstVert * stride, use20ByteVerts);
            }
            for (int q = 0; q < cutoutQuads; q++) {
                int dest = s.cutoutQuadDest[q] & 0xFF;
                int bucket = dest & 0x07;
                boolean downgraded = (dest & 0x80) != 0;
                if (downgraded) {
                    int dstVert = s.solidCursor[bucket];
                    s.solidCursor[bucket] = dstVert + 4;
                    packQuad(cutoutVb, cutoutBase + (q << 2) * MC_BLOCK_STRIDE,
                            s.solidOut, dstVert * stride, use20ByteVerts);
                } else {
                    int dstVert = s.cutoutCursor[bucket];
                    s.cutoutCursor[bucket] = dstVert + 4;
                    packQuad(cutoutVb, cutoutBase + (q << 2) * MC_BLOCK_STRIDE,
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

    /**
     * Packs {@code ChunkSectionLayer.TRANSLUCENT} quads from MC 26.2 {@code BLOCK} vertex
     * format into {@code GpuPackedVertex16} or {@code GpuPackedVertex20}, preserving MC's
     * exact CPU quad order (NO normal re-bucketing) along with RGBA8 biome tint, alpha,
     * and UV2 lightmap. Zero steady-state allocations.
     *
     * @return the populated {@link TranslucentPackResult}, or {@code null} if any vertex
     *         fails bounds/format validation (caller must fall back to MC translucent draw).
     */
    public static TranslucentPackResult packTranslucent(
            ByteBuffer translucentVb, int translucentVertCount, boolean use20ByteVerts) {
        if (translucentVertCount < 0 || (translucentVertCount & 3) != 0) {
            return null;
        }
        if (translucentVertCount > 0 && (translucentVb == null || translucentVb.remaining() < translucentVertCount * MC_BLOCK_STRIDE)) {
            return null;
        }

        Scratch s = SCRATCH.get();
        TranslucentPackResult res = s.translucentResult;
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
                        || x < POS_MIN || x > POS_MAX
                        || y < POS_MIN || y > POS_MAX
                        || z < POS_MIN || z > POS_MAX) {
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
                packQuad(translucentVb, base + qVert * MC_BLOCK_STRIDE,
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

    private static boolean classifyAndValidate(
            ByteBuffer src, int baseOff, int quadCount,
            boolean isCutout, boolean use20ByteVerts, boolean allowDowngrade,
            byte[] outDest, PackResult res) {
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

    private static int classifyNormalBucket(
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

    private static void packQuad(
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

    private static int clampU8(int value) {
        if (value < 0) return 0;
        if (value > 255) return 255;
        return value;
    }

    private static int clampU16(int value) {
        if (value < 0) return 0;
        if (value > 65535) return 65535;
        return value;
    }
}
