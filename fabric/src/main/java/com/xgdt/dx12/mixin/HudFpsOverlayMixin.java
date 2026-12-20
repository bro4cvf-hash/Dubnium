package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12FpsOverlay;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Renders the GL4DX12 FPS / 1% Low / 0.1% Low overlay every frame after the debug overlay pass.
 */
@Mixin(Hud.class)
public abstract class HudFpsOverlayMixin {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Inject(
        method = "extractDebugOverlay(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V",
        at = @At("RETURN"),
        remap = false)
    private void gl4dx12$renderFpsOverlay(GuiGraphicsExtractor graphics, CallbackInfo ci) {
        Dx12FpsOverlay.render(this.minecraft, graphics);
    }
}
