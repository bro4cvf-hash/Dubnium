package com.xgdt.dx12.terrain;

import com.xgdt.dx12.mixin.SectionCompilerAccessor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Direct 1-pass section compiler driving {@link DirectTerrainMesher.DirectSectionBuilder}.
 */
final class DirectTerrainCompiler {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");
    private static final AtomicBoolean LOGGED_DIRECT_ERROR = new AtomicBoolean();

    static final boolean COMPILER_FIELDS_AVAILABLE = true;

    static final AtomicLong DIRECT_OK = new AtomicLong();
    static final AtomicLong DIRECT_FALLBACK = new AtomicLong();
    static final AtomicLong DIRECT_ERROR = new AtomicLong();

    private static final ThreadLocal<DirectMeshScratch> THREAD_SCRATCH =
            ThreadLocal.withInitial(DirectMeshScratch::new);

    private DirectTerrainCompiler() {}

    static SectionCompiler.Results tryCompileDirect(
            SectionCompiler compiler,
            SectionPos sectionPos,
            RenderSectionRegion region,
            GpuTerrainManager mgr) {
        if (compiler == null || sectionPos == null || region == null || mgr == null) {
            DIRECT_FALLBACK.incrementAndGet();
            return null;
        }

        SectionCompilerAccessor acc = (SectionCompilerAccessor) compiler;
        final boolean ambientOcclusion = acc.dx12$ambientOcclusion();
        final boolean cutoutLeaves = acc.dx12$cutoutLeaves();
        final BlockStateModelSet blockModelSet = acc.dx12$blockModelSet();
        final FluidStateModelSet fluidModelSet = acc.dx12$fluidModelSet();
        final BlockColors blockColors = acc.dx12$blockColors();

        DirectMeshScratch scratch = THREAD_SCRATCH.get();
        DirectTerrainMesher.DirectSectionBuilder builder = scratch.builder;
        builder.reset(mgr.isUse20ByteVerts());
        scratch.fluidOutput.reset();

        SectionCompiler.Results results = new SectionCompiler.Results();
        int minX = sectionPos.minBlockX();
        int minY = sectionPos.minBlockY();
        int minZ = sectionPos.minBlockZ();
        BlockPos.MutableBlockPos pos = scratch.pos;
        VisGraph visGraph = new VisGraph();
        boolean gpuWater = GpuTerrainConfig.shouldUseGpuWater();

        BlockModelLighter.enableCaching();
        try {
            ModelBlockRenderer modelBlockRenderer = scratch.getModelBlockRenderer(ambientOcclusion, blockColors);
            FluidRenderer fluidRenderer = scratch.getFluidRenderer(fluidModelSet);
            DirectTerrainMesher.DirectBlockQuadOutput quadOutput = scratch.quadOutput;
            DirectTerrainMesher.DirectBlockQuadOutput forceOpaqueOutput = scratch.forceOpaqueOutput;
            DirectTerrainMesher.DirectFluidOutput fluidOutput = scratch.fluidOutput;

            for (int y = minY; y < minY + 16; y++) {
                for (int z = minZ; z < minZ + 16; z++) {
                    for (int x = minX; x < minX + 16; x++) {
                        pos.set(x, y, z);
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
                                    SectionPos.sectionRelative(x),
                                    SectionPos.sectionRelative(y),
                                    SectionPos.sectionRelative(z),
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
                }
            }
        } catch (Throwable t) {
            scratch.modelBlockRenderer = null;
            DIRECT_ERROR.incrementAndGet();
            if (LOGGED_DIRECT_ERROR.compareAndSet(false, true)) {
                LOGGER.warn("DirectTerrainMesher failed on section {}; falling back to vanilla compiler (further errors suppressed)",
                        sectionPos, t);
            }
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
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        final DirectTerrainMesher.DirectSectionBuilder builder = new DirectTerrainMesher.DirectSectionBuilder();
        final DirectTerrainMesher.DirectBlockQuadOutput quadOutput =
                new DirectTerrainMesher.DirectBlockQuadOutput(builder, false);
        final DirectTerrainMesher.DirectBlockQuadOutput forceOpaqueOutput =
                new DirectTerrainMesher.DirectBlockQuadOutput(builder, true);
        final DirectTerrainMesher.DirectFluidOutput fluidOutput =
                new DirectTerrainMesher.DirectFluidOutput(builder);

        ModelBlockRenderer modelBlockRenderer;
        private boolean cachedAo;
        private BlockColors cachedBlockColors;

        private FluidRenderer fluidRenderer;
        private FluidStateModelSet cachedFluidModelSet;

        ModelBlockRenderer getModelBlockRenderer(boolean ao, BlockColors blockColors) {
            if (modelBlockRenderer == null || cachedAo != ao || cachedBlockColors != blockColors) {
                modelBlockRenderer = new ModelBlockRenderer(ao, true, blockColors);
                cachedAo = ao;
                cachedBlockColors = blockColors;
            }
            return modelBlockRenderer;
        }

        FluidRenderer getFluidRenderer(FluidStateModelSet fluidModelSet) {
            if (fluidRenderer == null || cachedFluidModelSet != fluidModelSet) {
                fluidRenderer = new FluidRenderer(fluidModelSet);
                cachedFluidModelSet = fluidModelSet;
            }
            return fluidRenderer;
        }
    }
}
