package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.entity.GpuEntityConfig;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Marks the {@code GameRenderer.renderItemInHand} pass so GPU entity capture skips
 * first-person arms/hands (which render with {@code hudProjection} and a cleared
 * Reverse-Z depth buffer rather than the world camera projection).
 */
@Mixin(GameRenderer.class)
public class GameRendererHandPassMixin {
    @Inject(method = "renderItemInHand", at = @At("HEAD"), remap = false)
    private void dx12_enterHandPass(
            CameraRenderState cameraRenderState, PlayerRenderState playerRenderState, GpuTextureView targetView, CallbackInfo ci) {
        GpuEntityConfig.enterHandPass();
    }

    @Inject(method = "renderItemInHand", at = @At("RETURN"), remap = false)
    private void dx12_exitHandPass(
            CameraRenderState cameraRenderState, PlayerRenderState playerRenderState, GpuTextureView targetView, CallbackInfo ci) {
        GpuEntityConfig.exitHandPass();
    }
}
