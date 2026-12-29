package com.xgdt.dx12.mixin;

import com.xgdt.dx12.gui.DebugChartMerge;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.debugchart.AbstractDebugChart;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 3B: Batches consecutive {@link ColoredRectangleRenderState} bars emitted during
 * {@link AbstractDebugChart#extractRenderState} to cut per-bar state overhead in F3 charts.
 *
 * <p>Registered mixin classes:
 * <ul>
 *   <li>{@code DebugChartMergeMixin}</li>
 *   <li>{@code DebugChartMergeMixin$AbstractDebugChartMixin}</li>
 * </ul>
 */
@Mixin(value = GuiRenderState.class, remap = false)
public abstract class DebugChartMergeMixin implements DebugChartMerge.FlushableState {

    @Shadow
    public abstract void addGuiElement(GuiElementRenderState state);

    @Unique
    private final DebugChartMerge.Batch<ColoredRectangleRenderState> dx12_chartBatch =
            new DebugChartMerge.Batch<>();

    @Unique
    private boolean dx12_flushingChartBatch;

    @Unique
    @Override
    public void dx12_flushDebugChartBatch() {
        if (this.dx12_flushingChartBatch || this.dx12_chartBatch.isEmpty()) {
            return;
        }
        this.dx12_flushingChartBatch = true;
        try {
            GuiElementRenderState emitted = DebugChartMerge.drainToRenderState(this.dx12_chartBatch);
            if (emitted != null) {
                this.addGuiElement(emitted);
            }
        } finally {
            this.dx12_flushingChartBatch = false;
        }
    }

    @Inject(
            method = "addGuiElement(Lnet/minecraft/client/renderer/state/gui/GuiElementRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_mergeDebugChartElement(GuiElementRenderState state, CallbackInfo ci) {
        if (this.dx12_flushingChartBatch) {
            return;
        }
        if (state instanceof ColoredRectangleRenderState rect
                && DebugChartMerge.isActive((GuiRenderState) (Object) this)) {
            ScreenRectangle bounds = rect.bounds();
            if (bounds != null) {
                if (this.dx12_chartBatch.offer(
                        rect,
                        rect.pipeline(),
                        rect.textureSetup(),
                        rect.scissorArea(),
                        bounds.left(),
                        bounds.top(),
                        bounds.right(),
                        bounds.bottom())) {
                    ci.cancel();
                    return;
                }
                dx12_flushDebugChartBatch();
                this.dx12_chartBatch.offer(
                        rect,
                        rect.pipeline(),
                        rect.textureSetup(),
                        rect.scissorArea(),
                        bounds.left(),
                        bounds.top(),
                        bounds.right(),
                        bounds.bottom());
                ci.cancel();
                return;
            }
        }
        dx12_flushDebugChartBatch();
    }

    @Inject(
            method = "addText(Lnet/minecraft/client/renderer/state/gui/GuiTextRenderState;)V",
            at = @At("HEAD"),
            remap = false)
    private void dx12_flushBeforeAddText(GuiTextRenderState state, CallbackInfo ci) {
        dx12_flushDebugChartBatch();
    }

    @Inject(
            method = "addItem(Lnet/minecraft/client/renderer/state/gui/GuiItemRenderState;)V",
            at = @At("HEAD"),
            remap = false)
    private void dx12_flushBeforeAddItem(GuiItemRenderState state, CallbackInfo ci) {
        dx12_flushDebugChartBatch();
    }

    @Inject(
            method = "addPicturesInPictureState(Lnet/minecraft/client/renderer/state/gui/pip/PictureInPictureRenderState;)V",
            at = @At("HEAD"),
            remap = false)
    private void dx12_flushBeforeAddPip(PictureInPictureRenderState state, CallbackInfo ci) {
        dx12_flushDebugChartBatch();
    }

    @Inject(
            method = "addBlitToCurrentLayer(Lnet/minecraft/client/renderer/state/gui/BlitRenderState;)V",
            at = @At("HEAD"),
            remap = false)
    private void dx12_flushBeforeAddBlit(BlitRenderState state, CallbackInfo ci) {
        dx12_flushDebugChartBatch();
    }

    @Inject(
            method = "addGlyphToCurrentLayer(Lnet/minecraft/client/renderer/state/gui/GuiElementRenderState;)V",
            at = @At("HEAD"),
            remap = false)
    private void dx12_flushBeforeAddGlyph(GuiElementRenderState state, CallbackInfo ci) {
        dx12_flushDebugChartBatch();
    }

    @Inject(method = "nextStratum()V", at = @At("HEAD"), remap = false)
    private void dx12_flushBeforeNextStratum(CallbackInfo ci) {
        dx12_flushDebugChartBatch();
    }

    @Inject(method = "blurBeforeThisStratum()V", at = @At("HEAD"), remap = false)
    private void dx12_flushBeforeBlur(CallbackInfo ci) {
        dx12_flushDebugChartBatch();
    }

    @Inject(method = "up()V", at = @At("HEAD"), remap = false)
    private void dx12_flushBeforeUp(CallbackInfo ci) {
        dx12_flushDebugChartBatch();
    }

    @Inject(method = "reset()V", at = @At("HEAD"), remap = false)
    private void dx12_flushBeforeReset(CallbackInfo ci) {
        dx12_flushDebugChartBatch();
    }

    @Mixin(value = AbstractDebugChart.class, remap = false)
    public abstract static class AbstractDebugChartMixin {

        @Inject(
                method = "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;III)V",
                at = @At("HEAD"),
                remap = false)
        private void dx12_enterDebugChart(
                GuiGraphicsExtractor graphics, int x, int width, int unused, CallbackInfo ci) {
            if (graphics != null) {
                DebugChartMerge.enter(graphics.guiRenderState);
            }
        }

        @Inject(
                method = "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;III)V",
                at = @At("RETURN"),
                remap = false)
        private void dx12_exitDebugChart(
                GuiGraphicsExtractor graphics, int x, int width, int unused, CallbackInfo ci) {
            if (graphics != null) {
                DebugChartMerge.exit(graphics.guiRenderState);
            }
        }
    }
}
