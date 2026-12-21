package com.xgdt.dx12.terrain;

import java.lang.reflect.Field;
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

    private static final Field FIELD_AMBIENT_OCCLUSION;
    private static final Field FIELD_CUTOUT_LEAVES;
    private static final Field FIELD_BLOCK_MODEL_SET;
    private static final Field FIELD_FLUID_MODEL_SET;
    private static final Field FIELD_BLOCK_COLORS;
    static final boolean COMPILER_FIELDS_AVAILABLE;

    static final AtomicLong DIRECT_OK = new AtomicLong();
    static final AtomicLong DIRECT_FALLBACK = new AtomicLong();
    static final AtomicLong DIRECT_ERROR = new AtomicLong();

    private static final ThreadLocal<DirectMeshScratch> THREAD_SCRATCH =
            ThreadLocal.withInitial(DirectMeshScratch::new);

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

    private DirectTerrainCompiler() {}

    static SectionCompiler.Results tryCompileDirect(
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
        DirectTerrainMesher.DirectSectionBuilder builder = scratch.builder;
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
            DirectTerrainMesher.DirectBlockQuadOutput quadOutput = scratch.quadOutput;
            DirectTerrainMesher.DirectBlockQuadOutput forceOpaqueOutput = scratch.forceOpaqueOutput;
            DirectTerrainMesher.DirectFluidOutput fluidOutput = scratch.fluidOutput;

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
        } catch (Throwable t) {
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
        final DirectTerrainMesher.DirectSectionBuilder builder = new DirectTerrainMesher.DirectSectionBuilder();
        final DirectTerrainMesher.DirectBlockQuadOutput quadOutput =
                new DirectTerrainMesher.DirectBlockQuadOutput(builder, false);
        final DirectTerrainMesher.DirectBlockQuadOutput forceOpaqueOutput =
                new DirectTerrainMesher.DirectBlockQuadOutput(builder, true);
        final DirectTerrainMesher.DirectFluidOutput fluidOutput =
                new DirectTerrainMesher.DirectFluidOutput(builder);
    }
}
