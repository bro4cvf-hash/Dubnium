package com.xgdt.dx12.mixin;

import com.xgdt.dx12.gui.HudDirtyTracker;
import com.xgdt.dx12.gui.mixinhelp.GuiRenderStateUnionTracker;
import java.util.List;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.ScreenArea;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 17B: Fast intersection checks for {@link GuiRenderState}.
 *
 * <p>Verified from MC 26.2 bytecode ({@code GuiRenderState.class} / {@code GuiRenderState$Node.class}):
 * <ul>
 *   <li>Every stratum is a singly-linked linear chain of {@code Node}s connected via
 *       {@code parent}/{@code up}.</li>
 *   <li>Vanilla {@code navigateToAboveHighestElementWithIntersectingBounds} walks from the top node
 *       down to root calling {@code hasIntersection} on all 4 lists ({@code elementStates},
 *       {@code itemStates}, {@code textStates}, {@code picturesInPictureStates}) without any
 *       node-level bounding-box early-reject.</li>
 *   <li>Vanilla {@code hasIntersection} uses {@code List.iterator()} and re-evaluates
 *       {@code bounds.left()/right()/top()/bottom()} inside {@code ScreenRectangle.intersects}
 *       for every element.</li>
 * </ul>
 *
 * <p>This mixin maintains a per-depth union bounding box ({@code minX, minY, maxX, maxY}) for the
 * active stratum (reusing primitive arrays, zero per-frame allocation) to skip all 4 lists in O(1)
 * when the query rectangle does not overlap the node's union bounds, hoists the query rect's 4 edge
 * ints once, and scans lists backwards with an indexed loop (zero iterator allocation).
 *
 * <p>Note on HUD dirty-retention: MC 26.2 {@link GuiRenderState#reset()} clears {@code strata} and
 * {@code itemModelIdentities} externally every frame before {@code Gui.extractRenderState} runs, so
 * dropping elements here would produce a blank or stale HUD. This mixin records a compact
 * primitive signature via {@link HudDirtyTracker} without altering rendered output. To skip
 * redundant HUD extraction safely, hook {@code net.minecraft.client.gui.Gui#extractRenderState}
 * (plus retained-layer replay in {@code GuiRenderer}) to separate static HUD strata from dynamic
 * crosshair/hit-flash/active {@code Screen} overlays.
 */
@Mixin(value = GuiRenderState.class, remap = false)
public abstract class GuiRenderStateFastMixin {

    @Shadow
    @Final
    private List<?> strata;

    @Shadow
    public abstract void up();

    @Unique
    private final GuiRenderStateUnionTracker dx12_tracker = new GuiRenderStateUnionTracker();

    @Inject(method = "reset()V", at = @At("HEAD"), remap = false)
    private void dx12_onReset(CallbackInfo ci) {
        this.dx12_tracker.onReset();
    }

    @Inject(method = "nextStratum()V", at = @At("RETURN"), remap = false)
    private void dx12_onNextStratum(CallbackInfo ci) {
        this.dx12_tracker.onNextStratum((GuiRenderState) (Object) this);
    }

    @Inject(method = "up()V", at = @At("RETURN"), remap = false)
    private void dx12_onUp(CallbackInfo ci) {
        this.dx12_tracker.onUp((GuiRenderState) (Object) this);
    }

    /**
     * All 4 {@code addItem}, {@code addText}, {@code addPicturesInPictureState}, and
     * {@code addGuiElement} methods call {@code addDebugRectangleIfEnabled(bounds)} right after
     * inserting into the current node, so a single HEAD inject captures all 4 additions.
     */
    @Inject(
            method = "addDebugRectangleIfEnabled(Lnet/minecraft/client/gui/navigation/ScreenRectangle;)V",
            at = @At("HEAD"),
            remap = false)
    private void dx12_onAddElementBounds(ScreenRectangle bounds, CallbackInfo ci) {
        this.dx12_tracker.onAddElementBounds(bounds);
    }

    @Inject(
            method = "addBlitToCurrentLayer(Lnet/minecraft/client/renderer/state/gui/BlitRenderState;)V",
            at = @At("HEAD"),
            remap = false)
    private void dx12_onAddBlit(BlitRenderState state, CallbackInfo ci) {
        this.dx12_tracker.onAddBlit(state);
    }

    @Inject(method = "forEachItem(Ljava/util/function/Consumer;)V", at = @At("HEAD"), remap = false)
    private void dx12_invalidateOnForEachItem(CallbackInfo ci) {
        this.dx12_tracker.invalidateUnion();
    }

    @Inject(method = "forEachText(Ljava/util/function/Consumer;)V", at = @At("HEAD"), remap = false)
    private void dx12_invalidateOnForEachText(CallbackInfo ci) {
        this.dx12_tracker.invalidateUnion();
    }

    @Inject(method = "forEachPictureInPicture(Ljava/util/function/Consumer;)V", at = @At("HEAD"), remap = false)
    private void dx12_invalidateOnForEachPip(CallbackInfo ci) {
        this.dx12_tracker.invalidateUnion();
    }

    @Inject(
            method = "navigateToAboveHighestElementWithIntersectingBounds(Lnet/minecraft/client/gui/navigation/ScreenRectangle;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_fastNavigate(ScreenRectangle bounds, CallbackInfo ci) {
        int result = this.dx12_tracker.tryFastNavigate(
                (GuiRenderState) (Object) this, this.strata.getLast(), bounds);
        if (result == 0) {
            return;
        }
        if (result == 2) {
            this.up();
        }
        ci.cancel();
    }

    @Inject(
            method = "hasIntersection(Lnet/minecraft/client/gui/navigation/ScreenRectangle;Ljava/util/List;)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_fastHasIntersection(
            ScreenRectangle bounds, List<? extends ScreenArea> list, CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(GuiRenderStateUnionTracker.hasIntersection(bounds, list));
    }
}
