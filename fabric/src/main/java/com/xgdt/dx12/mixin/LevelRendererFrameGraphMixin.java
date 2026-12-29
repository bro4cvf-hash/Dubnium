package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12FrameGraph;
import com.xgdt.dx12.dx12.PerfClock;
import com.xgdt.dx12.entity.GpuEntityPrePass;
import com.xgdt.dx12.terrain.mixinhelp.GpuTerrainPrePass;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Coordinates DirectXmod's per-frame {@link Dx12FrameGraph} lifecycle around
 * {@link LevelRenderer#render}.
 */
@Mixin(value = LevelRenderer.class, remap = false)
public class LevelRendererFrameGraphMixin {
    @Unique
    private static boolean dx12_beginErrorLogged;
    @Unique
    private static boolean dx12_endErrorLogged;

    @Inject(method = "render", at = @At("HEAD"), remap = false)
    private void dx12_frameGraphBegin(
            GraphicsResourceAllocator resourceAllocator,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            GpuBufferSlice shaderFog,
            Vector4f fogColor,
            boolean shouldRenderSky,
            boolean isOit,
            CallbackInfo ci) {
        try {
            PerfClock.advanceFrame();
            GpuTerrainPrePass.resetFrame();
            GpuEntityPrePass.resetFrame();
            Dx12FrameGraph.beginLevelFrame();
        } catch (Throwable t) {
            if (!dx12_beginErrorLogged) {
                dx12_beginErrorLogged = true;
                System.err.println("[dx12-framegraph] beginLevelFrame error: " + t);
            }
        }
    }

    @Inject(
            method = "lambda$addMainPass$0",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/renderpearl/api/device/GpuDevice;createCommandEncoder()Lcom/mojang/renderpearl/api/commands/CommandEncoder;"),
            remap = false)
    private void dx12_terrainPrePassCull(
            GpuBufferSlice fog,
            boolean isOit,
            ChunkSectionsToRender chunksToRender,
            FeatureRenderDispatcher.PreparedFrame preparedFrame,
            boolean hasAlwaysOnTop,
            boolean alwaysOnTopFlag,
            CallbackInfo ci) {
        GpuTerrainPrePass.prepareAndCullPrePass();
        GpuEntityPrePass.preparePrePass();
    }

    @Inject(method = "render", at = @At("RETURN"), remap = false)
    private void dx12_frameGraphEnd(
            GraphicsResourceAllocator resourceAllocator,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            GpuBufferSlice shaderFog,
            Vector4f fogColor,
            boolean shouldRenderSky,
            boolean isOit,
            CallbackInfo ci) {
        try {
            Dx12FrameGraph.endLevelFrame(Dx12Device.sharedEncoder());
        } catch (Throwable t) {
            if (!dx12_endErrorLogged) {
                dx12_endErrorLogged = true;
                System.err.println("[dx12-framegraph] endLevelFrame error: " + t);
            }
        }
    }
}
