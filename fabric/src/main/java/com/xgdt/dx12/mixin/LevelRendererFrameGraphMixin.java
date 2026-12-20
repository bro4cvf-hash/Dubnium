package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12FrameGraph;
import com.xgdt.dx12.dx12.PerfClock;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.LevelRenderer;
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
            DeltaTracker deltaTracker,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            Matrix4fc modelViewMatrix,
            GpuBufferSlice shaderFog,
            Vector4f fogColor,
            boolean shouldRenderSky,
            CallbackInfo ci) {
        try {
            PerfClock.advanceFrame();
            Dx12FrameGraph.beginLevelFrame();
        } catch (Throwable t) {
            if (!dx12_beginErrorLogged) {
                dx12_beginErrorLogged = true;
                System.err.println("[dx12-framegraph] beginLevelFrame error: " + t);
            }
        }
    }

    @Inject(method = "render", at = @At("RETURN"), remap = false)
    private void dx12_frameGraphEnd(
            GraphicsResourceAllocator resourceAllocator,
            DeltaTracker deltaTracker,
            boolean renderBlockOutline,
            CameraRenderState cameraRenderState,
            Matrix4fc modelViewMatrix,
            GpuBufferSlice shaderFog,
            Vector4f fogColor,
            boolean shouldRenderSky,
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
