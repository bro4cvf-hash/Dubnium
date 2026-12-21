package com.xgdt.dx12.terrain;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.foreign.MemorySegment;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;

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

    public static long getDirectOkCount() { return DirectTerrainCompiler.DIRECT_OK.get(); }
    public static long getDirectFallbackCount() { return DirectTerrainCompiler.DIRECT_FALLBACK.get(); }
    public static long getDirectErrorCount() { return DirectTerrainCompiler.DIRECT_ERROR.get(); }

    private DirectTerrainMesher() {}

    /**
     * Returns {@code true} when direct meshing is allowed (gated by
     * {@link GpuTerrainConfig#shouldUseDirectMesher()}).
     */
    public static boolean isEnabled() {
        return DirectTerrainCompiler.COMPILER_FIELDS_AVAILABLE && GpuTerrainConfig.shouldUseDirectMesher();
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
        return DirectTerrainCompiler.tryCompileDirect(compiler, sectionPos, region, mgr);
    }

    /**
     * Converts MC's packed {@code ARGB} int (from {@link QuadInstance#getColor(int)} or
     * {@link VertexConsumer#setColor(int)}) into the little-endian {@code RGBA8_UNORM}
     * ({@code ABGR}) int stored by {@code BufferBuilder.putRgba} and {@link GpuTerrainVertexPacker}.
     */
    public static int argbToAbgr(int argb) {
        return DirectTerrainPackMath.argbToAbgr(argb);
    }

    /**
     * Maps MC 26.2 {@link Direction} to our cardinal bucket index:
     * {@code 0:+X(EAST), 1:-X(WEST), 2:+Y(UP), 3:-Y(DOWN), 4:+Z(SOUTH), 5:-Z(NORTH)},
     * or {@code -1} if {@code dir == null}.
     */
    public static int directionToBucket(Direction dir) {
        return DirectTerrainPackMath.directionToBucket(dir);
    }

    /**
     * Packs MC's packed lightmap integer ({@code (sky << 16) | block}) into the exact
     * 16-bit light field produced by {@link GpuTerrainVertexPacker}.
     */
    public static short packLightFromPacked(int packedLight) {
        return DirectTerrainPackMath.packLightFromPacked(packedLight);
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
        private final DirectSectionAccumulator acc = new DirectSectionAccumulator();

        public DirectSectionBuilder() {}

        /** Resets the builder for a new section with zero heap allocations. */
        public void reset(boolean use20ByteVerts, boolean allowMaterialDowngrade) {
            acc.reset(use20ByteVerts, allowMaterialDowngrade);
        }

        /** Resets the builder using {@link GpuTerrainConfig#isMaterialDowngradeEnabled()}. */
        public void reset(boolean use20ByteVerts) {
            acc.reset(use20ByteVerts, GpuTerrainConfig.isMaterialDowngradeEnabled());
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
            return acc.pushQuad(
                    x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3,
                    color0, color1, color2, color3,
                    u0, v0, u1, v1, u2, v2, u3, v3,
                    light0, light1, light2, light3,
                    cardinalDirOrNeg1, cutout, translucent, animated);
        }

        public boolean isOverflowOrInvalid() { return acc.isOverflowOrInvalid(); }
        public boolean isUse20ByteVerts() { return acc.isUse20ByteVerts(); }
        public int getVertexStride() { return acc.getVertexStride(); }
        public int getDowngradedQuadCount() { return acc.getDowngradedQuadCount(); }
        public int getSolidQuadCount() { return acc.getSolidQuadCount(); }
        public int getSolidVertexCount() { return acc.getSolidVertexCount(); }
        public int getCutoutQuadCount() { return acc.getCutoutQuadCount(); }
        public int getCutoutVertexCount() { return acc.getCutoutVertexCount(); }
        public int getTranslucentQuadCount() { return acc.getTranslucentQuadCount(); }
        public int getTranslucentVertexCount() { return acc.getTranslucentVertexCount(); }
        public int getSolidBucketMask() { return acc.getSolidBucketMask(); }
        public int getCutoutBucketMask() { return acc.getCutoutBucketMask(); }
        public int getSolidBucketQuadCount(int bucket) { return acc.getSolidBucketQuadCount(bucket); }
        public int getCutoutBucketQuadCount(int bucket) { return acc.getCutoutBucketQuadCount(bucket); }
        public int getSolidByteSize() { return acc.getSolidByteSize(); }
        public int getCutoutByteSize() { return acc.getCutoutByteSize(); }
        public int getTranslucentByteSize() { return acc.getTranslucentByteSize(); }
        public float getLocalMinX() { return acc.getLocalMinX(); }
        public float getLocalMinY() { return acc.getLocalMinY(); }
        public float getLocalMinZ() { return acc.getLocalMinZ(); }
        public float getLocalMaxX() { return acc.getLocalMaxX(); }
        public float getLocalMaxY() { return acc.getLocalMaxY(); }
        public float getLocalMaxZ() { return acc.getLocalMaxZ(); }

        /** Writes solid bucketed vertices straight into {@code dst} at {@code dstByteOffset}. */
        public int emitSolid(MemorySegment dst, long dstByteOffset) { return acc.emitSolid(dst, dstByteOffset); }

        /** Writes cutout bucketed vertices straight into {@code dst} at {@code dstByteOffset}. */
        public int emitCutout(MemorySegment dst, long dstByteOffset) { return acc.emitCutout(dst, dstByteOffset); }

        /** Writes translucent vertices in exact emission order straight into {@code dst} at {@code dstByteOffset}. */
        public int emitTranslucent(MemorySegment dst, long dstByteOffset) { return acc.emitTranslucent(dst, dstByteOffset); }

        /** Fills bucket vertex prefix offsets for solid or cutout layer. */
        public void fillSolidBucketOffsets(int[] outOffsets7) { acc.fillSolidBucketOffsets(outOffsets7); }

        /** Fills bucket vertex prefix offsets for cutout layer. */
        public void fillCutoutBucketOffsets(int[] outOffsets7) { acc.fillCutoutBucketOffsets(outOffsets7); }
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
            DirectBlockQuadAdapter.put(builder, forceSolid, x, y, z, quad, instance);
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
}
