package com.xgdt.dx12.terrain;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Field;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.BakedQuad.MaterialInfo;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.joml.Vector3fc;

/**
 * Direct 1-pass section mesher that packs quads straight into 16B ({@code GpuPackedVertex16})
 * or 20B ({@code GpuPackedVertex20}) cardinal-bucketed terrain buffers or a target
 * {@link MemorySegment} (e.g. {@code Dx12Scene}'s static upload slab).
 *
 * <p>Eliminates intermediate {@code BufferBuilder}, {@code MeshData}, and per-section
 * {@code PendingOp.payload} copies while preserving byte-for-byte layout parity with
 * {@link GpuTerrainVertexPacker}.
 */
public final class DirectTerrainMesher {
    public static final int PACKED_STRIDE_16 = GpuTerrainVertexPacker.PACKED_STRIDE_16;
    public static final int PACKED_STRIDE_20 = GpuTerrainVertexPacker.PACKED_STRIDE_20;
    public static final int BUCKET_COUNT = GpuTerrainVertexPacker.BUCKET_COUNT;

    private static final float POS_OFFSET = 16.0f;
    private static final float POS_MIN = -16.0f;
    private static final float POS_MAX = 47.99f;
    private static final float POS_SCALE = 1024.0f;
    private static final float NORMAL_AXIS_THRESHOLD = 0.99f;
    private static final float NORMAL_AXIS_THRESHOLD_SQ = NORMAL_AXIS_THRESHOLD * NORMAL_AXIS_THRESHOLD;
    private static final float NORMAL_EPSILON_SQ = 1e-12f;

    private static final ValueLayout.OfShort LE_SHORT =
            ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfInt LE_INT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat LE_FLOAT =
            ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private static final Field FIELD_AMBIENT_OCCLUSION;
    private static final Field FIELD_CUTOUT_LEAVES;
    private static final Field FIELD_BLOCK_MODEL_SET;
    private static final Field FIELD_FLUID_MODEL_SET;
    private static final Field FIELD_BLOCK_COLORS;
    private static final boolean COMPILER_FIELDS_AVAILABLE;

    private static final AtomicLong DIRECT_OK = new AtomicLong();
    private static final AtomicLong DIRECT_FALLBACK = new AtomicLong();
    private static final AtomicLong DIRECT_ERROR = new AtomicLong();

    private static final ThreadLocal<DirectMeshScratch> THREAD_SCRATCH =
            ThreadLocal.withInitial(DirectMeshScratch::new);

    public static long getDirectOkCount() {
        return DIRECT_OK.get();
    }

    public static long getDirectFallbackCount() {
        return DIRECT_FALLBACK.get();
    }

    public static long getDirectErrorCount() {
        return DIRECT_ERROR.get();
    }

    static {
        Field ao = null, cl = null, bms = null, fms = null, bc = null;
        boolean ok = false;
        try {
            ao = SectionCompiler.class.getDeclaredField("ambientOcclusion");
            ao.setAccessible(true);
            cl = SectionCompiler.class.getDeclaredField("cutoutLeaves");
            cl.setAccessible(true);
            bms = SectionCompiler.class.getDeclaredField("blockModelSet");
            bms.setAccessible(true);
            fms = SectionCompiler.class.getDeclaredField("fluidModelSet");
            fms.setAccessible(true);
            bc = SectionCompiler.class.getDeclaredField("blockColors");
            bc.setAccessible(true);
            ok = true;
        } catch (Throwable ignored) {
            ok = false;
        }
        FIELD_AMBIENT_OCCLUSION = ao;
        FIELD_CUTOUT_LEAVES = cl;
        FIELD_BLOCK_MODEL_SET = bms;
        FIELD_FLUID_MODEL_SET = fms;
        FIELD_BLOCK_COLORS = bc;
        COMPILER_FIELDS_AVAILABLE = ok;
    }

    private DirectTerrainMesher() {}

    /**
     * Returns {@code true} when direct meshing is allowed (gated by
     * {@link GpuTerrainConfig#shouldUseDirectMesher()}).
     */
    public static boolean isEnabled() {
        return COMPILER_FIELDS_AVAILABLE && GpuTerrainConfig.shouldUseDirectMesher();
    }

    /**
     * Attempts to compile a section directly into packed 16B/20B cardinal-bucketed buffers
     * and enqueue it in {@link GpuTerrainManager}, bypassing vanilla {@code BufferBuilder},
     * {@code MeshData}, and {@link GpuTerrainVertexPacker}.
     *
     * <p>Preserves {@link VisGraph} occlusion culling ({@code results.visibilitySet}) and
     * {@code results.blockEntities} identically to {@code SectionCompiler.compile}.
     *
     * @return populated {@link SectionCompiler.Results} with empty {@code renderedLayers} on
     *         success, or {@code null} when the caller must fall back to vanilla
     *         {@code SectionCompiler.compile}.
     */
    public static SectionCompiler.Results tryCompileDirect(
            SectionCompiler compiler,
            SectionPos sectionPos,
            RenderSectionRegion region,
            GpuTerrainManager mgr) {
        if (!COMPILER_FIELDS_AVAILABLE || compiler == null || sectionPos == null || region == null || mgr == null) {
            DIRECT_FALLBACK.incrementAndGet();
            return null;
        }

        final boolean ambientOcclusion;
        final boolean cutoutLeaves;
        final BlockStateModelSet blockModelSet;
        final FluidStateModelSet fluidModelSet;
        final BlockColors blockColors;
        try {
            ambientOcclusion = FIELD_AMBIENT_OCCLUSION.getBoolean(compiler);
            cutoutLeaves = FIELD_CUTOUT_LEAVES.getBoolean(compiler);
            blockModelSet = (BlockStateModelSet) FIELD_BLOCK_MODEL_SET.get(compiler);
            fluidModelSet = (FluidStateModelSet) FIELD_FLUID_MODEL_SET.get(compiler);
            blockColors = (BlockColors) FIELD_BLOCK_COLORS.get(compiler);
        } catch (Throwable ignored) {
            DIRECT_ERROR.incrementAndGet();
            return null;
        }

        DirectMeshScratch scratch = THREAD_SCRATCH.get();
        DirectSectionBuilder builder = scratch.builder;
        builder.reset(mgr.isUse20ByteVerts());
        scratch.fluidOutput.reset();

        SectionCompiler.Results results = new SectionCompiler.Results();
        BlockPos origin = sectionPos.origin();
        BlockPos max = origin.offset(15, 15, 15);
        VisGraph visGraph = new VisGraph();
        boolean gpuWater = GpuTerrainConfig.shouldUseGpuWater();

        BlockModelLighter.enableCaching();
        try {
            ModelBlockRenderer modelBlockRenderer = new ModelBlockRenderer(ambientOcclusion, true, blockColors);
            FluidRenderer fluidRenderer = new FluidRenderer(fluidModelSet);
            DirectBlockQuadOutput quadOutput = scratch.quadOutput;
            DirectBlockQuadOutput forceOpaqueOutput = scratch.forceOpaqueOutput;
            DirectFluidOutput fluidOutput = scratch.fluidOutput;

            for (BlockPos pos : BlockPos.betweenClosed(origin, max)) {
                BlockState state = region.getBlockState(pos);
                if (state.isAir()) {
                    continue;
                }
                if (state.isSolidRender()) {
                    visGraph.setOpaque(pos);
                }
                if (state.hasBlockEntity()) {
                    BlockEntity be = region.getBlockEntity(pos);
                    if (be != null) {
                        results.blockEntities.add(be);
                    }
                }
                FluidState fluidState = state.getFluidState();
                if (!fluidState.isEmpty()) {
                    if (!gpuWater) {
                        DIRECT_FALLBACK.incrementAndGet();
                        return null;
                    }
                    fluidRenderer.tesselate(region, pos, fluidOutput, state, fluidState);
                    if (builder.isOverflowOrInvalid()) {
                        DIRECT_FALLBACK.incrementAndGet();
                        return null;
                    }
                }
                if (state.getRenderShape() == RenderShape.MODEL) {
                    BlockQuadOutput out = ModelBlockRenderer.forceOpaque(cutoutLeaves, state)
                            ? forceOpaqueOutput
                            : quadOutput;
                    modelBlockRenderer.tesselateBlock(
                            out,
                            SectionPos.sectionRelative(pos.getX()),
                            SectionPos.sectionRelative(pos.getY()),
                            SectionPos.sectionRelative(pos.getZ()),
                            region,
                            pos,
                            state,
                            blockModelSet.get(state),
                            state.getSeed(pos));
                    if (builder.isOverflowOrInvalid()) {
                        DIRECT_FALLBACK.incrementAndGet();
                        return null;
                    }
                }
            }
        } catch (Throwable ignored) {
            DIRECT_ERROR.incrementAndGet();
            return null;
        } finally {
            BlockModelLighter.clearCache();
        }

        if (!gpuWater && builder.getTranslucentQuadCount() > 0) {
            DIRECT_FALLBACK.incrementAndGet();
            return null;
        }
        if (!mgr.uploadDirectSection(
                sectionPos.asLong(),
                sectionPos.x(), sectionPos.y(), sectionPos.z(),
                builder)) {
            DIRECT_FALLBACK.incrementAndGet();
            return null;
        }

        results.visibilitySet = visGraph.resolve();
        DIRECT_OK.incrementAndGet();
        return results;
    }

    private static final class DirectMeshScratch {
        final DirectSectionBuilder builder = new DirectSectionBuilder();
        final DirectBlockQuadOutput quadOutput = new DirectBlockQuadOutput(builder, false);
        final DirectBlockQuadOutput forceOpaqueOutput = new DirectBlockQuadOutput(builder, true);
        final DirectFluidOutput fluidOutput = new DirectFluidOutput(builder);
    }

    /**
     * Converts MC's packed {@code ARGB} int (from {@link QuadInstance#getColor(int)} or
     * {@link VertexConsumer#setColor(int)}) into the little-endian {@code RGBA8_UNORM}
     * ({@code ABGR}) int stored by {@code BufferBuilder.putRgba} and {@link GpuTerrainVertexPacker}.
     */
    public static int argbToAbgr(int argb) {
        return (argb & 0xFF00FF00)
                | ((argb & 0x00FF0000) >>> 16)
                | ((argb & 0x000000FF) << 16);
    }

    /**
     * Maps MC 26.2 {@link Direction} to our cardinal bucket index:
     * {@code 0:+X(EAST), 1:-X(WEST), 2:+Y(UP), 3:-Y(DOWN), 4:+Z(SOUTH), 5:-Z(NORTH)},
     * or {@code -1} if {@code dir == null}.
     */
    public static int directionToBucket(Direction dir) {
        if (dir == null) {
            return -1;
        }
        return switch (dir) {
            case EAST -> 0;
            case WEST -> 1;
            case UP -> 2;
            case DOWN -> 3;
            case SOUTH -> 4;
            case NORTH -> 5;
        };
    }

    /**
     * Packs MC's packed lightmap integer ({@code (sky << 16) | block}) into the exact
     * 16-bit light field produced by {@link GpuTerrainVertexPacker}.
     */
    public static short packLightFromPacked(int packedLight) {
        int uv2x = (short) (packedLight & 0xFFFF);
        int uv2y = (short) ((packedLight >>> 16) & 0xFFFF);
        return (short) (clampU8(uv2x) | (clampU8(uv2y) << 8));
    }

    /**
     * Pure-Java quad accumulator that validates bounds/UVs, computes tight section AABB,
     * classifies cardinal buckets, applies conservative cutout-to-solid downgrade (skipping
     * animated sprites), preserves translucent emission order, and writes packed 16B or 20B
     * vertices directly into a target {@link MemorySegment}.
     *
     * <p>All {@code color0..3} parameters are little-endian {@code RGBA8_UNORM} ({@code ABGR})
     * ints matching {@link GpuTerrainVertexPacker}'s vertex layout byte-for-byte. Use
     * {@link #argbToAbgr(int)} when converting from MC {@code ARGB}.
     *
     * <p>All {@code light0..3} parameters are MC packed light coordinates
     * ({@code (uv2y << 16) | (uv2x & 0xFFFF)}).
     */
    public static final class DirectSectionBuilder {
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

        public DirectSectionBuilder() {
            for (int b = 0; b < BUCKET_COUNT; b++) {
                solidBuckets[b] = new int[INITIAL_BUCKET_CAP_INTS];
                cutoutBuckets[b] = new int[INITIAL_BUCKET_CAP_INTS];
            }
        }

        /** Resets the builder for a new section with zero heap allocations. */
        public void reset(boolean use20ByteVerts, boolean allowMaterialDowngrade) {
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

        /** Resets the builder using {@link GpuTerrainConfig#isMaterialDowngradeEnabled()}. */
        public void reset(boolean use20ByteVerts) {
            reset(use20ByteVerts, GpuTerrainConfig.isMaterialDowngradeEnabled());
        }

        /**
         * Pushes one quad directly into the packed accumulator.
         *
         * @param cardinalDirOrNeg1 bucket {@code 0..5} when known cardinal, or {@code < 0} to
         *                          classify via cross-product normal test
         * @param cutout            {@code true} for cutout layer quads
         * @param translucent       {@code true} for translucent layer quads (preserves exact order)
         * @param animated          {@code true} if sprite is animated (prevents cutout→solid downgrade)
         * @return {@code true} if accepted, {@code false} if rejected (marks {@link #isOverflowOrInvalid()})
         */
        public boolean pushQuad(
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
                    translucentData = growIntArray(translucentData, needed);
                }
                dst = translucentData;
                dstIntOff = translucentQuads * quadInts;
                translucentQuads++;
            } else {
                int bucket = (cardinalDirOrNeg1 >= 0 && cardinalDirOrNeg1 < 6)
                        ? cardinalDirOrNeg1
                        : classifyNormalBucket(x0, y0, z0, x1, y1, z1, x2, y2, z2);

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
                        cutoutBuckets[bucket] = growIntArray(cutoutBuckets[bucket], needed);
                    }
                    dst = cutoutBuckets[bucket];
                    dstIntOff = qIdx * quadInts;
                    cutoutBucketQuads[bucket] = qIdx + 1;
                } else {
                    int qIdx = solidBucketQuads[bucket];
                    int needed = (qIdx + 1) * quadInts;
                    if (solidBuckets[bucket].length < needed) {
                        solidBuckets[bucket] = growIntArray(solidBuckets[bucket], needed);
                    }
                    dst = solidBuckets[bucket];
                    dstIntOff = qIdx * quadInts;
                    solidBucketQuads[bucket] = qIdx + 1;
                }
            }

            int vertInts = use20ByteVerts ? 5 : 4;
            writePackedVertex(dst, dstIntOff, x0, y0, z0, color0, u0, v0, light0, use20ByteVerts);
            writePackedVertex(dst, dstIntOff + vertInts, x1, y1, z1, color1, u1, v1, light1, use20ByteVerts);
            writePackedVertex(dst, dstIntOff + (vertInts << 1), x2, y2, z2, color2, u2, v2, light2, use20ByteVerts);
            writePackedVertex(dst, dstIntOff + vertInts * 3, x3, y3, z3, color3, u3, v3, light3, use20ByteVerts);
            return true;
        }

        public boolean isOverflowOrInvalid() {
            return overflowOrInvalid;
        }

        public boolean isUse20ByteVerts() {
            return use20ByteVerts;
        }

        public int getVertexStride() {
            return vertexStride;
        }

        public int getDowngradedQuadCount() {
            return downgradedQuadCount;
        }

        public int getSolidQuadCount() {
            int sum = 0;
            for (int b = 0; b < BUCKET_COUNT; b++) {
                sum += solidBucketQuads[b];
            }
            return sum;
        }

        public int getSolidVertexCount() {
            return getSolidQuadCount() << 2;
        }

        public int getCutoutQuadCount() {
            int sum = 0;
            for (int b = 0; b < BUCKET_COUNT; b++) {
                sum += cutoutBucketQuads[b];
            }
            return sum;
        }

        public int getCutoutVertexCount() {
            return getCutoutQuadCount() << 2;
        }

        public int getTranslucentQuadCount() {
            return translucentQuads;
        }

        public int getTranslucentVertexCount() {
            return translucentQuads << 2;
        }

        public int getSolidBucketMask() {
            int mask = 0;
            for (int b = 0; b < BUCKET_COUNT; b++) {
                if (solidBucketQuads[b] > 0) {
                    mask |= (1 << b);
                }
            }
            return mask;
        }

        public int getCutoutBucketMask() {
            int mask = 0;
            for (int b = 0; b < BUCKET_COUNT; b++) {
                if (cutoutBucketQuads[b] > 0) {
                    mask |= (1 << b);
                }
            }
            return mask;
        }

        public int getSolidBucketQuadCount(int bucket) {
            return solidBucketQuads[bucket];
        }

        public int getCutoutBucketQuadCount(int bucket) {
            return cutoutBucketQuads[bucket];
        }

        public int getSolidByteSize() {
            return getSolidVertexCount() * vertexStride;
        }

        public int getCutoutByteSize() {
            return getCutoutVertexCount() * vertexStride;
        }

        public int getTranslucentByteSize() {
            return getTranslucentVertexCount() * vertexStride;
        }

        public float getLocalMinX() {
            return hasAnyVertex() ? localMinX : 0.0f;
        }

        public float getLocalMinY() {
            return hasAnyVertex() ? localMinY : 0.0f;
        }

        public float getLocalMinZ() {
            return hasAnyVertex() ? localMinZ : 0.0f;
        }

        public float getLocalMaxX() {
            return hasAnyVertex() ? localMaxX : 0.0f;
        }

        public float getLocalMaxY() {
            return hasAnyVertex() ? localMaxY : 0.0f;
        }

        public float getLocalMaxZ() {
            return hasAnyVertex() ? localMaxZ : 0.0f;
        }

        private boolean hasAnyVertex() {
            return getSolidQuadCount() + getCutoutQuadCount() + translucentQuads > 0;
        }

        /**
         * Writes solid bucketed vertices straight into {@code dst} at {@code dstByteOffset}.
         *
         * @return number of bytes written
         */
        public int emitSolid(MemorySegment dst, long dstByteOffset) {
            return emitBuckets(solidBuckets, solidBucketQuads, dst, dstByteOffset);
        }

        /**
         * Writes cutout bucketed vertices straight into {@code dst} at {@code dstByteOffset}.
         *
         * @return number of bytes written
         */
        public int emitCutout(MemorySegment dst, long dstByteOffset) {
            return emitBuckets(cutoutBuckets, cutoutBucketQuads, dst, dstByteOffset);
        }

        /**
         * Writes translucent vertices in exact emission order straight into {@code dst}
         * at {@code dstByteOffset}.
         *
         * @return number of bytes written
         */
        public int emitTranslucent(MemorySegment dst, long dstByteOffset) {
            int ints = translucentQuads * quadInts;
            if (ints == 0) {
                return 0;
            }
            MemorySegment.copy(translucentData, 0, dst, LE_INT, dstByteOffset, ints);
            return ints << 2;
        }

        /**
         * Fills bucket vertex prefix offsets for solid or cutout layer.
         */
        public void fillSolidBucketOffsets(int[] outOffsets7) {
            int cursor = 0;
            for (int b = 0; b < BUCKET_COUNT; b++) {
                outOffsets7[b] = cursor;
                cursor += solidBucketQuads[b] << 2;
            }
        }

        /**
         * Fills bucket vertex prefix offsets for cutout layer.
         */
        public void fillCutoutBucketOffsets(int[] outOffsets7) {
            int cursor = 0;
            for (int b = 0; b < BUCKET_COUNT; b++) {
                outOffsets7[b] = cursor;
                cursor += cutoutBucketQuads[b] << 2;
            }
        }

        private int emitBuckets(int[][] buckets, int[] quadCounts, MemorySegment dst, long dstByteOffset) {
            long cursor = dstByteOffset;
            for (int b = 0; b < BUCKET_COUNT; b++) {
                int ints = quadCounts[b] * quadInts;
                if (ints > 0) {
                    MemorySegment.copy(buckets[b], 0, dst, LE_INT, cursor, ints);
                    cursor += (long) ints << 2;
                }
            }
            return (int) (cursor - dstByteOffset);
        }

        private boolean validateVertex(float x, float y, float z, float u, float v) {
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)
                    || x < POS_MIN || x > POS_MAX
                    || y < POS_MIN || y > POS_MAX
                    || z < POS_MIN || z > POS_MAX) {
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

    /**
     * MC 26.2 {@link BlockQuadOutput} adapter feeding quads directly into a
     * {@link DirectSectionBuilder} without touching {@code BufferBuilder}.
     */
    public static final class DirectBlockQuadOutput implements BlockQuadOutput {
        private final DirectSectionBuilder builder;
        private final boolean forceSolid;

        public DirectBlockQuadOutput(DirectSectionBuilder builder) {
            this(builder, false);
        }

        public DirectBlockQuadOutput(DirectSectionBuilder builder, boolean forceSolid) {
            this.builder = builder;
            this.forceSolid = forceSolid;
        }

        @Override
        public void put(float x, float y, float z, BakedQuad quad, QuadInstance instance) {
            if (builder.isOverflowOrInvalid()) {
                return;
            }
            MaterialInfo mat = quad.materialInfo();
            ChunkSectionLayer layer = mat.layer();
            boolean translucent = !forceSolid && layer == ChunkSectionLayer.TRANSLUCENT;
            boolean cutout = !forceSolid && layer == ChunkSectionLayer.CUTOUT;
            TextureAtlasSprite sprite = mat.sprite();
            boolean animated = sprite != null && sprite.contents().isAnimated();
            int emission = mat.lightEmission();

            Vector3fc p0 = quad.position0();
            Vector3fc p1 = quad.position1();
            Vector3fc p2 = quad.position2();
            Vector3fc p3 = quad.position3();

            long uv0 = quad.packedUV0();
            long uv1 = quad.packedUV1();
            long uv2 = quad.packedUV2();
            long uv3 = quad.packedUV3();

            int bucket = directionToBucket(quad.direction());

            builder.pushQuad(
                    p0.x() + x, p0.y() + y, p0.z() + z,
                    p1.x() + x, p1.y() + y, p1.z() + z,
                    p2.x() + x, p2.y() + y, p2.z() + z,
                    p3.x() + x, p3.y() + y, p3.z() + z,
                    argbToAbgr(instance.getColor(0)),
                    argbToAbgr(instance.getColor(1)),
                    argbToAbgr(instance.getColor(2)),
                    argbToAbgr(instance.getColor(3)),
                    UVPair.unpackU(uv0), UVPair.unpackV(uv0),
                    UVPair.unpackU(uv1), UVPair.unpackV(uv1),
                    UVPair.unpackU(uv2), UVPair.unpackV(uv2),
                    UVPair.unpackU(uv3), UVPair.unpackV(uv3),
                    instance.getLightCoordsWithEmission(0, emission),
                    instance.getLightCoordsWithEmission(1, emission),
                    instance.getLightCoordsWithEmission(2, emission),
                    instance.getLightCoordsWithEmission(3, emission),
                    bucket,
                    cutout,
                    translucent,
                    animated);
        }
    }

    /**
     * MC 26.2 {@link FluidRenderer.Output} adapter accumulating 4 fluid vertices per quad
     * straight into a {@link DirectSectionBuilder}.
     */
    public static final class DirectFluidOutput implements FluidRenderer.Output {
        private final DirectFluidVertexConsumer solidConsumer;
        private final DirectFluidVertexConsumer cutoutConsumer;
        private final DirectFluidVertexConsumer translucentConsumer;

        public DirectFluidOutput(DirectSectionBuilder builder) {
            this.solidConsumer = new DirectFluidVertexConsumer(builder, false, false);
            this.cutoutConsumer = new DirectFluidVertexConsumer(builder, true, false);
            this.translucentConsumer = new DirectFluidVertexConsumer(builder, false, true);
        }

        public void reset() {
            solidConsumer.reset();
            cutoutConsumer.reset();
            translucentConsumer.reset();
        }

        @Override
        public VertexConsumer getBuilder(ChunkSectionLayer layer) {
            if (layer == ChunkSectionLayer.TRANSLUCENT) {
                return translucentConsumer;
            }
            if (layer == ChunkSectionLayer.CUTOUT) {
                return cutoutConsumer;
            }
            return solidConsumer;
        }
    }

    private static final class DirectFluidVertexConsumer implements VertexConsumer {
        private final DirectSectionBuilder builder;
        private final boolean cutout;
        private final boolean translucent;

        private final float[] px = new float[4];
        private final float[] py = new float[4];
        private final float[] pz = new float[4];
        private final int[] col = new int[4];
        private final float[] pu = new float[4];
        private final float[] pv = new float[4];
        private final int[] light = new int[4];
        private int count;

        DirectFluidVertexConsumer(DirectSectionBuilder builder, boolean cutout, boolean translucent) {
            this.builder = builder;
            this.cutout = cutout;
            this.translucent = translucent;
        }

        void reset() {
            count = 0;
        }

        private void flushIfQuadComplete() {
            if (count == 4) {
                count = 0;
                // Fluids can be animated (water/lava); always pass animated=true.
                builder.pushQuad(
                        px[0], py[0], pz[0],
                        px[1], py[1], pz[1],
                        px[2], py[2], pz[2],
                        px[3], py[3], pz[3],
                        col[0], col[1], col[2], col[3],
                        pu[0], pv[0], pu[1], pv[1],
                        pu[2], pv[2], pu[3], pv[3],
                        light[0], light[1], light[2], light[3],
                        -1,
                        cutout,
                        translucent,
                        true);
            }
        }

        @Override
        public void addVertex(
                float x, float y, float z,
                int colorArgb,
                float u, float v,
                int packedOverlay,
                int packedLight,
                float nx, float ny, float nz) {
            int i = count;
            px[i] = x;
            py[i] = y;
            pz[i] = z;
            col[i] = argbToAbgr(colorArgb);
            pu[i] = u;
            pv[i] = v;
            light[i] = packedLight;
            count = i + 1;
            flushIfQuadComplete();
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            int i = count;
            px[i] = x;
            py[i] = y;
            pz[i] = z;
            col[i] = 0xFFFFFFFF;
            pu[i] = 0.0f;
            pv[i] = 0.0f;
            light[i] = 0;
            count = i + 1;
            flushIfQuadComplete();
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            int idx = (count == 0 ? 3 : count - 1);
            col[idx] = (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16) | ((a & 0xFF) << 24);
            return this;
        }

        @Override
        public VertexConsumer setColor(int colorArgb) {
            int idx = (count == 0 ? 3 : count - 1);
            col[idx] = argbToAbgr(colorArgb);
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            int idx = (count == 0 ? 3 : count - 1);
            pu[idx] = u;
            pv[idx] = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            int idx = (count == 0 ? 3 : count - 1);
            light[idx] = (u & 0xFFFF) | ((v & 0xFFFF) << 16);
            return this;
        }

        @Override
        public VertexConsumer setNormal(float nx, float ny, float nz) {
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }

    /**
     * Exact vertex packing matching {@link GpuTerrainVertexPacker#packQuad} word-for-word.
     */
    private static void writePackedVertex(
            int[] dst,
            int intOff,
            float x,
            float y,
            float z,
            int abgrColor,
            float u,
            float v,
            int packedLight,
            boolean use20ByteVerts) {
        int px = clampU16(Math.round((x + POS_OFFSET) * POS_SCALE));
        int py = clampU16(Math.round((y + POS_OFFSET) * POS_SCALE));
        int pz = clampU16(Math.round((z + POS_OFFSET) * POS_SCALE));
        int light = packLightFromPacked(packedLight) & 0xFFFF;

        dst[intOff] = (px & 0xFFFF) | ((py & 0xFFFF) << 16);
        dst[intOff + 1] = (pz & 0xFFFF) | (light << 16);
        dst[intOff + 2] = abgrColor;
        if (use20ByteVerts) {
            dst[intOff + 3] = Float.floatToRawIntBits(u);
            dst[intOff + 4] = Float.floatToRawIntBits(v);
        } else {
            int pu = clampU16(Math.round(u * 65535.0f));
            int pv = clampU16(Math.round(v * 65535.0f));
            dst[intOff + 3] = (pu & 0xFFFF) | ((pv & 0xFFFF) << 16);
        }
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
        float threshSq = NORMAL_AXIS_THRESHOLD_SQ * lenSq;
        if (nx * nx >= threshSq) return nx > 0.0f ? 0 : 1; // +X / -X
        if (ny * ny >= threshSq) return ny > 0.0f ? 2 : 3; // +Y / -Y
        if (nz * nz >= threshSq) return nz > 0.0f ? 4 : 5; // +Z / -Z
        return 6;
    }

    private static int[] growIntArray(int[] arr, int needed) {
        int next = Math.max(arr.length, 64);
        while (next < needed) {
            next = Math.max(next * 2, needed);
        }
        return Arrays.copyOf(arr, next);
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
