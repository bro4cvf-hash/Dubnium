package com.xgdt.dx12.terrain;

import java.nio.ByteBuffer;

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

    private static final ThreadLocal<GpuTerrainVertexPackScratch> SCRATCH =
            ThreadLocal.withInitial(GpuTerrainVertexPackScratch::new);

    private GpuTerrainVertexPacker() {}

    /**
     * Reusable packing output owned by the calling thread's {@link GpuTerrainVertexPackScratch}.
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
     * Reusable translucent packing output owned by the calling thread's {@link GpuTerrainVertexPackScratch}.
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
        return GpuTerrainVertexPackOps.packOpaque(
                SCRATCH.get(), solidVb, solidVertCount, cutoutVb, cutoutVertCount,
                use20ByteVerts, allowMaterialDowngrade);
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
        return GpuTerrainVertexPackOps.packTranslucent(
                SCRATCH.get(), translucentVb, translucentVertCount, use20ByteVerts);
    }
}
