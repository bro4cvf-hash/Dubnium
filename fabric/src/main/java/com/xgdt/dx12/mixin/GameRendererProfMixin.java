package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12RenderProf;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * P50：拆分 GameRenderer 的 extract（渲染状态提取）与 render（命令录制），
 * 并单独测量 renderLevel（世界渲染，render 的子集）。
 */
@Mixin(GameRenderer.class)
public class GameRendererProfMixin {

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
    }

    @Inject(method = "renderLevel", at = @At("RETURN"), remap = false)
    private void dx12_profRenderLevelReturn(DeltaTracker deltaTracker, CallbackInfo ci) {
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
}
