package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.lod.LodVoxelCache;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;

/**
 * Render-pass recording for heightfield backdrop and single/multi-pass HZB voxel LOD
 * draws extracted from {@code Dx12LodRenderer}.
 */
public final class LodVoxelPass {
    private static final int[] PASS_LOAD_OP_LOAD = {0};
    private static final byte[] PASS_CLEAR_NONE = {0};

    private final long[] passColorHandles = new long[1];
    private int frameVoxelUniformOffset = -1;

    public void renderPasses(long ctx, Dx12Config config, LodVoxelStore store,
                             LodHeightfieldBuilder heightfield, LodPipelines pipelines,
                             LodUniforms uniforms, LodCoverageMask coverageMaskObj,
                             Dx12GpuTexture color, Dx12GpuTexture depth,
                             int width, int height, long pipeline, int uniformOffset,
                             boolean hasHeightfield, CameraRenderState camera,
                             GameRenderState renderState, LevelRenderState levelState,
                             int seaLevel, float[] voxelViewProj,
                             float fogStart, float fogEnd,
                             long coverageMask, long voxelAtlas) {
        this.frameVoxelUniformOffset = -1;
        int colorFormat = color.getFormat().ordinal();
        boolean gpuCull = !store.cull.voxelCullFailed && store.cull.voxelCullEntryCount > 0
            && store.cull.voxelCullPipeline != 0L;
        boolean hzb = gpuCull
            && config.getHzb() == 1
            && !store.cull.hzbDisabled
            && coverageMaskObj.depthView() != null
            && !coverageMaskObj.depthView().isClosed();
        float cameraX = (float) camera.pos.x;
        float cameraY = (float) camera.pos.y;
        float cameraZ = (float) camera.pos.z;
        if (gpuCull) {
            store.cull.dispatchVoxelCullClear(ctx, 3);
            store.cull.dispatchVoxelCull(ctx, voxelViewProj, cameraX, cameraY, cameraZ,
                hzb ? LodRenderConstants.VOXEL_CULL_MODE_INNER
                    : LodRenderConstants.VOXEL_CULL_MODE_ALL, 0);
            gpuCull = !store.cull.voxelCullFailed;
            if (!gpuCull) {
                hzb = false;
            }
        }

        this.passColorHandles[0] = color.handle();
        Dx12Native.dx12BeginRenderPass(ctx, this.passColorHandles, PASS_LOAD_OP_LOAD,
            PASS_CLEAR_NONE, null, depth.handle(), 0, (byte) 0, 0.0, 0, 0, width, height);
        try {
            boolean heightfieldVisible = LodRenderConstants.HEIGHTFIELD_ENABLED && hasHeightfield
                && camera.pos.y > seaLevel + 9.0;
            if (heightfieldVisible) {
                LodHeightfieldSlot slot = heightfield.geometry();
                Dx12Native.dx12SetPipeline(ctx, pipeline, true);
                Dx12Native.dx12SetVertexBuffer(ctx, 0, slot.vertexBuffer.handle(), 0L,
                    LodRenderConstants.VERTEX_STRIDE);
                uniforms.pushUniform(ctx, uniformOffset);
                if (slot.quadMode) {
                    Dx12Native.dx12SetIndexBuffer(ctx,
                        heightfield.compute().quadIndexBuffer().handle(), 1);
                    Dx12Native.dx12DrawIndexedIndirect(ctx, slot.argsBuffer.handle(), 0L, 1);
                } else {
                    Dx12Native.dx12SetIndexBuffer(ctx, slot.indexBuffer.handle(), 1);
                    Dx12Native.dx12DrawIndexed(ctx, slot.indexCount, 1, 0, 0, 0);
                }
            }
            drawVoxelRing(ctx, store, pipelines, uniforms, camera, renderState, levelState,
                colorFormat, seaLevel, voxelViewProj, fogStart, fogEnd,
                coverageMask, voxelAtlas, gpuCull, true, !hzb, true, false);
            if (!hzb) {
                drawVoxelRing(ctx, store, pipelines, uniforms, camera, renderState, levelState,
                    colorFormat, seaLevel, voxelViewProj, fogStart, fogEnd,
                    coverageMask, voxelAtlas, gpuCull, true, false, false, true);
                drawVoxelRing(ctx, store, pipelines, uniforms, camera, renderState, levelState,
                    colorFormat, seaLevel, voxelViewProj, fogStart, fogEnd,
                    coverageMask, voxelAtlas, gpuCull, false, true, false, true);
            }
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }

        if (hzb) {
            boolean grid = store.cull.buildHzbGrid(ctx, width, height, coverageMaskObj.depthView());
            store.cull.dispatchVoxelCull(ctx, voxelViewProj, cameraX, cameraY, cameraZ,
                grid ? LodRenderConstants.VOXEL_CULL_MODE_OUTER_HZB
                    : LodRenderConstants.VOXEL_CULL_MODE_OUTER, 0);
            boolean outerGpu = !store.cull.voxelCullFailed;
            store.cull.copyCullCounters(ctx, store.cull.voxelCullReadbackOuter);
            Dx12Native.dx12BeginRenderPass(ctx, this.passColorHandles, PASS_LOAD_OP_LOAD,
                PASS_CLEAR_NONE, null, depth.handle(), 0, (byte) 0, 0.0, 0, 0, width, height);
            try {
                drawVoxelRing(ctx, store, pipelines, uniforms, camera, renderState, levelState,
                    colorFormat, seaLevel, voxelViewProj, fogStart, fogEnd,
                    coverageMask, voxelAtlas, outerGpu, !outerGpu, true, true, false);
                if (!outerGpu) {
                    drawVoxelRing(ctx, store, pipelines, uniforms, camera, renderState, levelState,
                        colorFormat, seaLevel, voxelViewProj, fogStart, fogEnd,
                        coverageMask, voxelAtlas, false, true, false, false, true);
                    drawVoxelRing(ctx, store, pipelines, uniforms, camera, renderState, levelState,
                        colorFormat, seaLevel, voxelViewProj, fogStart, fogEnd,
                        coverageMask, voxelAtlas, false, false, true, false, true);
                }
            } finally {
                Dx12Native.dx12EndRenderPass(ctx);
            }
            if (outerGpu) {
                boolean grid2 = store.cull.buildHzbGrid(
                    ctx, width, height, coverageMaskObj.depthView());
                store.cull.dispatchVoxelCullClear(ctx, 2);
                store.cull.dispatchVoxelCull(ctx, voxelViewProj, cameraX, cameraY, cameraZ,
                    grid2 ? LodRenderConstants.VOXEL_CULL_MODE_FAR_HZB
                        : LodRenderConstants.VOXEL_CULL_MODE_FAR, 0);
                boolean farGpu = !store.cull.voxelCullFailed;
                Dx12Native.dx12BeginRenderPass(ctx, this.passColorHandles, PASS_LOAD_OP_LOAD,
                    PASS_CLEAR_NONE, null, depth.handle(), 0, (byte) 0, 0.0, 0, 0, width, height);
                try {
                    drawVoxelRing(ctx, store, pipelines, uniforms, camera, renderState, levelState,
                        colorFormat, seaLevel, voxelViewProj, fogStart, fogEnd,
                        coverageMask, voxelAtlas, farGpu, !farGpu, true, true, false);
                    drawVoxelRing(ctx, store, pipelines, uniforms, camera, renderState, levelState,
                        colorFormat, seaLevel, voxelViewProj, fogStart, fogEnd,
                        coverageMask, voxelAtlas, farGpu, true, false, false, true);
                    drawVoxelRing(ctx, store, pipelines, uniforms, camera, renderState, levelState,
                        colorFormat, seaLevel, voxelViewProj, fogStart, fogEnd,
                        coverageMask, voxelAtlas, farGpu, false, true, false, true);
                } finally {
                    Dx12Native.dx12EndRenderPass(ctx);
                }
            }
        }

        store.cull.copyCullCounters(ctx, store.cull.voxelCullReadback);
        if (!hzb) {
            store.cull.copyCullCounters(ctx, store.cull.voxelCullReadbackOuter);
        }
    }

    private void drawVoxelRing(long ctx, LodVoxelStore store, LodPipelines pipelines,
                               LodUniforms uniforms, CameraRenderState camera,
                               GameRenderState renderState, LevelRenderState levelState,
                               int colorFormat, int seaLevel, float[] voxelViewProj,
                               float fogStart, float fogEnd,
                               long coverageMask, long voxelAtlas, boolean gpuCull,
                               boolean nearRing, boolean farRing,
                               boolean drawOpaque, boolean drawGlass) {
        Dx12GpuBuffer voxelBuffer = store.buffers.vertexBuffers[store.buffers.vertexSlot];
        if (voxelBuffer == null || store.buffers.indexBuffer == null) {
            return;
        }
        store.voxelOpaqueDraws.clear();
        store.voxelGlassDraws.clear();
        if (!gpuCull) {
            Frustum frustum = camera.cullFrustum;
            for (LodMeshGpu gpu : store.voxelDrawnGpu) {
                boolean near = gpu.aabb.maxX - gpu.aabb.minX <= 16.5;
                if (near ? !nearRing : !farRing) {
                    continue;
                }
                if (frustum != null && !frustum.isVisible(gpu.aabb)) {
                    continue;
                }
                if (gpu.opaqueFaces > 0) {
                    store.voxelOpaqueDraws.add(gpu);
                }
                if (gpu.glassDrawFaces > 0) {
                    store.voxelGlassDraws.add(gpu);
                }
            }
        }
        boolean hasOpaque = gpuCull || !store.voxelOpaqueDraws.isEmpty();
        boolean hasGlass = gpuCull || !store.voxelGlassDraws.isEmpty();
        if (!(drawOpaque && hasOpaque) && !(drawGlass && hasGlass)) {
            return;
        }
        int voxelUniform = this.frameVoxelUniformOffset;
        if (voxelUniform < 0) {
            LodVoxelCache voxelCache = LodVoxelCache.getInstance();
            voxelUniform = uniforms.writeUniforms(voxelViewProj, camera, renderState, levelState,
                fogStart, fogEnd, voxelCache.anchorX(), voxelCache.anchorZ(), seaLevel);
            this.frameVoxelUniformOffset = voxelUniform;
        }
        boolean farArgs = gpuCull && farRing && !nearRing;
        long opaqueArgs = farArgs ? store.cull.voxelFarOpaqueArgsGpu.handle()
            : store.cull.voxelOpaqueArgsGpu.handle();
        long glassArgs = farArgs ? store.cull.voxelFarGlassArgsGpu.handle()
            : store.cull.voxelGlassArgsGpu.handle();
        long counterOffset = farArgs ? 8L : 0L;

        if (drawOpaque && hasOpaque) {
            long voxelPipeline = pipelines.voxelPipelineFor(colorFormat);
            if (voxelPipeline != 0L) {
                Dx12Native.dx12SetPipeline(ctx, voxelPipeline, true);
                Dx12Native.dx12SetVertexBuffer(ctx, 0, voxelBuffer.handle(),
                    0L, LodRenderConstants.VOXEL_VERTEX_STRIDE);
                Dx12Native.dx12SetIndexBuffer(ctx, store.buffers.indexBuffer.handle(), 1);
                if (voxelAtlas != 0L) {
                    uniforms.pushVoxelTexture(ctx, voxelUniform, voxelAtlas, coverageMask);
                } else {
                    uniforms.pushVoxelNoTexture(ctx, voxelUniform, coverageMask);
                }
                if (gpuCull) {
                    Dx12Native.dx12DrawIndexedIndirectCount(ctx, opaqueArgs, 0L,
                        store.cull.voxelCullCounter.handle(), counterOffset,
                        store.cull.voxelCullArgsCapacity);
                } else {
                    int opaqueBase = store.buffers.fillVoxelArgs(store.voxelOpaqueDraws, true);
                    Dx12Native.dx12DrawIndexedIndirect(ctx, store.buffers.argsBuffer.handle(),
                        (long) opaqueBase * 4L, store.voxelOpaqueDraws.size());
                }
            }
        }
        if (drawGlass && hasGlass) {
            long glassPipeline = pipelines.voxelGlassPipelineFor(colorFormat);
            if (glassPipeline != 0L) {
                Dx12Native.dx12SetPipeline(ctx, glassPipeline, true);
                Dx12Native.dx12SetVertexBuffer(ctx, 0, voxelBuffer.handle(),
                    0L, LodRenderConstants.VOXEL_VERTEX_STRIDE);
                Dx12Native.dx12SetIndexBuffer(ctx, store.buffers.indexBuffer.handle(), 1);
                if (voxelAtlas != 0L) {
                    uniforms.pushVoxelTexture(ctx, voxelUniform, voxelAtlas, coverageMask);
                } else {
                    uniforms.pushVoxelNoTexture(ctx, voxelUniform, coverageMask);
                }
                if (gpuCull) {
                    Dx12Native.dx12DrawIndexedIndirectCount(ctx, glassArgs, 0L,
                        store.cull.voxelCullCounter.handle(), counterOffset + 4L,
                        store.cull.voxelCullArgsCapacity);
                } else {
                    int glassBase = store.buffers.fillVoxelArgs(store.voxelGlassDraws, false);
                    Dx12Native.dx12DrawIndexedIndirect(ctx, store.buffers.argsBuffer.handle(),
                        (long) glassBase * 4L, store.voxelGlassDraws.size());
                }
            }
        }
    }
}
