package com.xgdt.dx12.mixin;

import java.util.ArrayList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Item 3A: pre-sizes {@code GuiRenderState$Node}'s lazy {@link ArrayList} fields to avoid
 * repeated backing-array growth allocations during HUD/UI extraction.
 */
@Mixin(targets = "net.minecraft.client.renderer.state.gui.GuiRenderState$Node", remap = false)
public abstract class GuiRenderStateNodePresizeMixin {
    @Redirect(
            method = "addGuiElement(Lnet/minecraft/client/renderer/state/gui/GuiElementRenderState;)V",
            at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"),
            remap = false)
    private ArrayList<?> dx12_presizeElementStates() {
        return new ArrayList<>(64);
    }

    @Redirect(
            method = "addText(Lnet/minecraft/client/renderer/state/gui/GuiTextRenderState;)V",
            at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"),
            remap = false)
    private ArrayList<?> dx12_presizeTextStates() {
        return new ArrayList<>(16);
    }

    @Redirect(
            method = "addGlyph(Lnet/minecraft/client/renderer/state/gui/GuiElementRenderState;)V",
            at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"),
            remap = false)
    private ArrayList<?> dx12_presizeGlyphStates() {
        return new ArrayList<>(64);
    }
}
