package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.gui.GuiItemGlintOverlay;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Emits the separate enchantment glint overlay quad immediately after an item atlas blit
 * when {@code guiItemGlintSplit} is enabled and {@link GuiItemGlintOverlay#isOverlayPipelineAvailable()}
 * is {@code true}.
 */
@Mixin(GuiRenderer.class)
public abstract class GuiItemGlintMixin {

    @Shadow @Final private GuiRenderState renderState;

    @Inject(method = "submitBlitFromItemAtlas", at = @At("TAIL"))
    private void dx12$submitGlintOverlay(GuiItemRenderState itemState,
                                         GuiItemAtlas.SlotView slotView,
                                         CallbackInfo ci) {
        if (!Dx12Config.getInstance().isGuiItemGlintSplit()
                || !GuiItemGlintOverlay.isOverlayPipelineAvailable()) {
            return;
        }
        GuiItemGlintOverlay.submitIfEligible(this.renderState, itemState, slotView);
    }
}
