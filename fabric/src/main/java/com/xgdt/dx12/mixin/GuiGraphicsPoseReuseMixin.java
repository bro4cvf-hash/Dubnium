package com.xgdt.dx12.mixin;

import com.xgdt.dx12.gui.GuiPosePool;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.joml.Matrix3x2fStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Phase 6B: Reuses the frame's {@link Matrix3x2fStack}(16) inside
 * {@link GuiGraphicsExtractor#GuiGraphicsExtractor(net.minecraft.client.Minecraft, net.minecraft.client.renderer.state.gui.GuiRenderState, int, int)}
 * via {@link GuiPosePool}, scoped strictly to {@link Gui#extractRenderState}.
 */
@Mixin(GuiGraphicsExtractor.class)
public class GuiGraphicsPoseReuseMixin {
    @Redirect(
            method = "<init>(Lnet/minecraft/client/Minecraft;Lnet/minecraft/client/renderer/state/gui/GuiRenderState;II)V",
            at = @At(value = "NEW", target = "(I)Lorg/joml/Matrix3x2fStack;")
    )
    private static Matrix3x2fStack dx12_borrowPoseStack(int size) {
        return GuiPosePool.acquire(size);
    }

    @Mixin(Gui.class)
    public static class GuiScopeMixin {
        @Inject(
                method = "extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V",
                at = @At("HEAD")
        )
        private void dx12_enterGuiScope(
                DeltaTracker deltaTracker,
                boolean renderLevel,
                boolean isLoading,
                CallbackInfo ci) {
            GuiPosePool.enterGuiScope();
        }

        @Inject(
                method = "extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V",
                at = @At("RETURN")
        )
        private void dx12_exitGuiScope(
                DeltaTracker deltaTracker,
                boolean renderLevel,
                boolean isLoading,
                CallbackInfo ci) {
            GuiPosePool.exitGuiScope();
        }
    }
}
