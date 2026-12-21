package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.textures.GpuTexture;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.dx12.Dx12WorldProf;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.DebugCrosshairRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * P50：拆分 GameRenderer 的 extract（渲染状态提取）与 render（命令录制），
 * 并单独测量 renderLevel（世界渲染，render 的子集）。
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererProfMixin {

    @Shadow
    private void renderItemInHand(CameraRenderState cameraRenderState, float partialTicks, Matrix4fc modelViewMatrix) {
        throw new AssertionError();
    }

    @Inject(method = "extract", at = @At("HEAD"), remap = false)
    private void dx12_profExtractHead(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
        Dx12RenderProf.begin(Dx12RenderProf.EXTRACT);
    }

    @Inject(method = "extract", at = @At("RETURN"), remap = false)
    private void dx12_profExtractReturn(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
        Dx12RenderProf.end(Dx12RenderProf.EXTRACT);
    }

    @Inject(method = "render", at = @At("HEAD"), remap = false)
    private void dx12_profRenderHead(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
        Dx12RenderProf.begin(Dx12RenderProf.RENDER);
    }

    @Inject(method = "render", at = @At("RETURN"), remap = false)
    private void dx12_profRenderReturn(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
        Dx12RenderProf.end(Dx12RenderProf.RENDER);
    }

    @Inject(method = "renderLevel", at = @At("HEAD"), remap = false)
    private void dx12_profRenderLevelHead(DeltaTracker deltaTracker, CallbackInfo ci) {
        Dx12RenderProf.begin(Dx12RenderProf.WORLD);
        Dx12WorldProf.onHead();
    }

    @Inject(method = "renderLevel", at = @At("RETURN"), remap = false)
    private void dx12_profRenderLevelReturn(DeltaTracker deltaTracker, CallbackInfo ci) {
        Dx12WorldProf.onReturn();
        Dx12RenderProf.end(Dx12RenderProf.WORLD);
    }

    @Redirect(
        method = "extract(Lnet/minecraft/client/DeltaTracker;Z)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LightmapRenderStateExtractor;extract(Lnet/minecraft/client/renderer/state/LightmapRenderState;F)V"),
        remap = false)
    private void dx12_profExtractLightmap(LightmapRenderStateExtractor extractor, LightmapRenderState state, float partialTick) {
        Dx12RenderProf.begin(Dx12RenderProf.EXT_LIGHTMAP);
        try {
            extractor.extract(state, partialTick);
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.EXT_LIGHTMAP);
        }
    }

    @Redirect(
        method = "extract(Lnet/minecraft/client/DeltaTracker;Z)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/Gui;extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V"),
        remap = false)
    private void dx12_profExtractGui(Gui gui, DeltaTracker deltaTracker, boolean advanceGameTime, boolean isGameLoadFinished) {
        Dx12RenderProf.begin(Dx12RenderProf.EXT_GUI);
        try {
            gui.extractRenderState(deltaTracker, advanceGameTime, isGameLoadFinished);
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.EXT_GUI);
        }
    }

    @Redirect(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lorg/joml/Matrix4fc;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Lorg/joml/Vector4f;Z)V"),
        remap = false)
    private void dx12_profLevelRender(LevelRenderer lr, GraphicsResourceAllocator alloc,
                                      DeltaTracker dt, boolean outline, CameraRenderState cam,
                                      Matrix4fc mv, GpuBufferSlice fog, Vector4f fogColor, boolean sky) {
        Dx12WorldProf.onLvlStart();
        try {
            lr.render(alloc, dt, outline, cam, mv, fog, fogColor, sky);
        } finally {
            Dx12WorldProf.onLvlEnd();
        }
    }

    @Redirect(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/blaze3d/systems/CommandEncoder;clearDepthTexture(Lcom/mojang/blaze3d/textures/GpuTexture;D)V"),
        remap = false)
    private void dx12_profClearDepth(CommandEncoder enc, GpuTexture tex, double d) {
        Dx12WorldProf.onClrStart();
        try {
            enc.clearDepthTexture(tex, d);
        } finally {
            Dx12WorldProf.onClrEnd();
        }
    }

    @Redirect(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lnet/minecraft/client/renderer/state/level/CameraRenderState;FLorg/joml/Matrix4fc;)V"),
        remap = false)
    private void dx12_profHand(GameRenderer self, CameraRenderState cam, float pt, Matrix4fc mv) {
        Dx12WorldProf.begin(Dx12WorldProf.HAND);
        try {
            this.renderItemInHand(cam, pt, mv);
        } finally {
            Dx12WorldProf.end(Dx12WorldProf.HAND);
        }
    }

    @Redirect(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;renderAllFeatures(Lnet/minecraft/client/renderer/SubmitNodeStorage;)V"),
        remap = false)
    private void dx12_profFeatAll(FeatureRenderDispatcher d, SubmitNodeStorage s) {
        Dx12WorldProf.begin(Dx12WorldProf.FEATURES_ALL);
        try {
            d.renderAllFeatures(s);
        } finally {
            Dx12WorldProf.end(Dx12WorldProf.FEATURES_ALL);
        }
    }

    @Redirect(
        method = "renderLevel",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/DebugCrosshairRenderer;render(Lnet/minecraft/client/renderer/state/level/CameraRenderState;I)V"),
        remap = false)
    private void dx12_profCrosshair(DebugCrosshairRenderer r, CameraRenderState cam, int scale) {
        Dx12WorldProf.begin(Dx12WorldProf.CROSSHAIR);
        try {
            r.render(cam, scale);
        } finally {
            Dx12WorldProf.end(Dx12WorldProf.CROSSHAIR);
        }
    }
}
