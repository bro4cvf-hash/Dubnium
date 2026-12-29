package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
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
import net.minecraft.client.renderer.state.level.PlayerRenderState;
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
    private void renderItemInHand(CameraRenderState cameraRenderState, PlayerRenderState playerRenderState, GpuTextureView target) {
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
    private void dx12_profRenderHead(CallbackInfo ci) {
        Dx12RenderProf.begin(Dx12RenderProf.RENDER);
    }

    @Inject(method = "render", at = @At("RETURN"), remap = false)
    private void dx12_profRenderReturn(CallbackInfo ci) {
        Dx12RenderProf.end(Dx12RenderProf.RENDER);
    }

    @Inject(method = "renderLevel", at = @At("HEAD"), remap = false)
    private void dx12_profRenderLevelHead(CallbackInfo ci) {
        Dx12RenderProf.begin(Dx12RenderProf.WORLD);
        Dx12WorldProf.onHead();
    }

    @Inject(method = "renderLevel", at = @At("RETURN"), remap = false)
    private void dx12_profRenderLevelReturn(CallbackInfo ci) {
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
            target = "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V"),
        remap = false)
    private void dx12_profLevelRender(LevelRenderer lr, GraphicsResourceAllocator alloc,
                                      boolean outline, CameraRenderState cam,
                                      GpuBufferSlice fog, Vector4f fogColor, boolean sky, boolean isOit) {
        Dx12WorldProf.onLvlStart();
        try {
            lr.render(alloc, outline, cam, fog, fogColor, sky, isOit);
        } finally {
            Dx12WorldProf.onLvlEnd();
        }
    }

    @Redirect(
        method = "render3dHud",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;clearDepthTexture(Lcom/mojang/renderpearl/api/textures/GpuTexture;D)V"),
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
        method = "render3dHud",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"),
        remap = false)
    private void dx12_profHand(GameRenderer self, CameraRenderState cam, PlayerRenderState player, GpuTextureView target) {
        Dx12WorldProf.begin(Dx12WorldProf.HAND);
        try {
            this.renderItemInHand(cam, player, target);
        } finally {
            Dx12WorldProf.end(Dx12WorldProf.HAND);
        }
    }

    @Redirect(
        method = "renderItemInHand",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;renderAllFeatures(Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;)V"),
        remap = false)
    private void dx12_profFeatAll(RenderPass pass, FeatureRenderDispatcher.PreparedFrame frame) {
        Dx12WorldProf.begin(Dx12WorldProf.FEATURES_ALL);
        try {
            FeatureRenderDispatcher.renderAllFeatures(pass, frame);
        } finally {
            Dx12WorldProf.end(Dx12WorldProf.FEATURES_ALL);
        }
    }

    @Redirect(
        method = "render3dHud",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/DebugCrosshairRenderer;render(Lnet/minecraft/client/renderer/state/level/CameraRenderState;ILcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"),
        remap = false)
    private void dx12_profCrosshair(DebugCrosshairRenderer r, CameraRenderState cam, int scale,
                                    GpuTextureView color, GpuTextureView depth) {
        Dx12WorldProf.begin(Dx12WorldProf.CROSSHAIR);
        try {
            r.render(cam, scale, color, depth);
        } finally {
            Dx12WorldProf.end(Dx12WorldProf.CROSSHAIR);
        }
    }
}
