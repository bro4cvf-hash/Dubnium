package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.PerfClock;
import com.xgdt.dx12.gui.HudDirtyTracker;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.List;
import net.minecraft.SharedConstants;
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

    @Unique
    private static final int DX12_INITIAL_CAP = 32;

    @Unique
    private static final VarHandle DX12_CURRENT_VH;
    @Unique
    private static final VarHandle DX12_ELEMENT_STATES_VH;
    @Unique
    private static final VarHandle DX12_ITEM_STATES_VH;
    @Unique
    private static final VarHandle DX12_TEXT_STATES_VH;
    @Unique
    private static final VarHandle DX12_PIP_STATES_VH;
    @Unique
    private static final boolean DX12_VH_OK;

    static {
        VarHandle currentVh = null;
        VarHandle elementVh = null;
        VarHandle itemVh = null;
        VarHandle textVh = null;
        VarHandle pipVh = null;
        boolean ok = false;
        try {
            MethodHandles.Lookup baseLookup = MethodHandles.lookup();
            Class<?> nodeClass = Class.forName(
                    "net.minecraft.client.renderer.state.gui.GuiRenderState$Node",
                    false,
                    GuiRenderState.class.getClassLoader());
            MethodHandles.Lookup stateLookup = MethodHandles.privateLookupIn(GuiRenderState.class, baseLookup);
            MethodHandles.Lookup nodeLookup = MethodHandles.privateLookupIn(nodeClass, baseLookup);
            currentVh = stateLookup.findVarHandle(GuiRenderState.class, "current", nodeClass);
            elementVh = nodeLookup.findVarHandle(nodeClass, "elementStates", List.class);
            itemVh = nodeLookup.findVarHandle(nodeClass, "itemStates", List.class);
            textVh = nodeLookup.findVarHandle(nodeClass, "textStates", List.class);
            pipVh = nodeLookup.findVarHandle(nodeClass, "picturesInPictureStates", List.class);
            ok = true;
        } catch (Throwable t) {
            ok = false;
        }
        DX12_CURRENT_VH = currentVh;
        DX12_ELEMENT_STATES_VH = elementVh;
        DX12_ITEM_STATES_VH = itemVh;
        DX12_TEXT_STATES_VH = textVh;
        DX12_PIP_STATES_VH = pipVh;
        DX12_VH_OK = ok;
    }

    @Shadow
    @Final
    private List<?> strata;

    @Shadow
    public abstract void up();

    @Unique
    private Object[] dx12_nodes;
    @Unique
    private int[] dx12_unionMinX;
    @Unique
    private int[] dx12_unionMinY;
    @Unique
    private int[] dx12_unionMaxX;
    @Unique
    private int[] dx12_unionMaxY;
    @Unique
    private boolean[] dx12_unionSet;
    @Unique
    private int dx12_currentDepth;
    @Unique
    private int dx12_maxDepth;
    @Unique
    private Object dx12_trackedRoot;
    @Unique
    private boolean dx12_unionValid;

    @Unique
    private final HudDirtyTracker dx12_dirtyTracker = new HudDirtyTracker();

    @Unique
    private void dx12_ensureCapacity(int required) {
        if (this.dx12_nodes == null) {
            int cap = Math.max(DX12_INITIAL_CAP, required);
            this.dx12_nodes = new Object[cap];
            this.dx12_unionMinX = new int[cap];
            this.dx12_unionMinY = new int[cap];
            this.dx12_unionMaxX = new int[cap];
            this.dx12_unionMaxY = new int[cap];
            this.dx12_unionSet = new boolean[cap];
            return;
        }
        int oldCap = this.dx12_nodes.length;
        if (required <= oldCap) {
            return;
        }
        int newCap = Math.max(oldCap << 1, required);
        this.dx12_nodes = Arrays.copyOf(this.dx12_nodes, newCap);
        this.dx12_unionMinX = Arrays.copyOf(this.dx12_unionMinX, newCap);
        this.dx12_unionMinY = Arrays.copyOf(this.dx12_unionMinY, newCap);
        this.dx12_unionMaxX = Arrays.copyOf(this.dx12_unionMaxX, newCap);
        this.dx12_unionMaxY = Arrays.copyOf(this.dx12_unionMaxY, newCap);
        this.dx12_unionSet = Arrays.copyOf(this.dx12_unionSet, newCap);
    }

    @Unique
    private void dx12_expandUnion(ScreenRectangle bounds) {
        if (bounds == null) {
            return;
        }
        int d = this.dx12_currentDepth;
        int left = bounds.left();
        int top = bounds.top();
        int right = bounds.right();
        int bottom = bounds.bottom();
        if (!this.dx12_unionSet[d]) {
            this.dx12_unionSet[d] = true;
            this.dx12_unionMinX[d] = left;
            this.dx12_unionMinY[d] = top;
            this.dx12_unionMaxX[d] = right;
            this.dx12_unionMaxY[d] = bottom;
        } else {
            if (left < this.dx12_unionMinX[d]) this.dx12_unionMinX[d] = left;
            if (top < this.dx12_unionMinY[d]) this.dx12_unionMinY[d] = top;
            if (right > this.dx12_unionMaxX[d]) this.dx12_unionMaxX[d] = right;
            if (bottom > this.dx12_unionMaxY[d]) this.dx12_unionMaxY[d] = bottom;
        }
    }

    @Inject(method = "reset()V", at = @At("HEAD"), remap = false)
    private void dx12_onReset(CallbackInfo ci) {
        this.dx12_dirtyTracker.finishFrame(PerfClock.tick, false);
        this.dx12_unionValid = false;
    }

    @Inject(method = "nextStratum()V", at = @At("RETURN"), remap = false)
    private void dx12_onNextStratum(CallbackInfo ci) {
        this.dx12_dirtyTracker.recordStratum();
        if (!DX12_VH_OK || SharedConstants.DEBUG_RENDER_UI_LAYERING_RECTANGLES) {
            this.dx12_unionValid = false;
            return;
        }
        dx12_ensureCapacity(1);
        Object root = DX12_CURRENT_VH.get(this);
        this.dx12_trackedRoot = root;
        this.dx12_currentDepth = 0;
        this.dx12_maxDepth = 0;
        this.dx12_nodes[0] = root;
        this.dx12_unionSet[0] = false;
        this.dx12_unionValid = true;
    }

    @Inject(method = "up()V", at = @At("RETURN"), remap = false)
    private void dx12_onUp(CallbackInfo ci) {
        if (!this.dx12_unionValid) {
            return;
        }
        int d = ++this.dx12_currentDepth;
        dx12_ensureCapacity(d + 1);
        if (d > this.dx12_maxDepth) {
            this.dx12_maxDepth = d;
            this.dx12_unionSet[d] = false;
            this.dx12_nodes[d] = DX12_CURRENT_VH.get(this);
        }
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
        if (bounds != null) {
            this.dx12_dirtyTracker.recordBounds(bounds.left(), bounds.top(), bounds.right(), bounds.bottom());
        } else {
            this.dx12_dirtyTracker.recordNullElement();
        }
        if (!this.dx12_unionValid) {
            return;
        }
        if (SharedConstants.DEBUG_RENDER_UI_LAYERING_RECTANGLES) {
            this.dx12_unionValid = false;
            return;
        }
        dx12_expandUnion(bounds);
    }

    @Inject(
            method = "addBlitToCurrentLayer(Lnet/minecraft/client/renderer/state/gui/BlitRenderState;)V",
            at = @At("HEAD"),
            remap = false)
    private void dx12_onAddBlit(BlitRenderState state, CallbackInfo ci) {
        if (state != null) {
            ScreenRectangle bounds = state.bounds();
            if (bounds != null) {
                this.dx12_dirtyTracker.recordBounds(bounds.left(), bounds.top(), bounds.right(), bounds.bottom());
            } else {
                this.dx12_dirtyTracker.recordNullElement();
            }
            if (this.dx12_unionValid) {
                dx12_expandUnion(bounds);
            }
        }
    }

    @Inject(method = "forEachItem(Ljava/util/function/Consumer;)V", at = @At("HEAD"), remap = false)
    private void dx12_invalidateOnForEachItem(CallbackInfo ci) {
        this.dx12_unionValid = false;
    }

    @Inject(method = "forEachText(Ljava/util/function/Consumer;)V", at = @At("HEAD"), remap = false)
    private void dx12_invalidateOnForEachText(CallbackInfo ci) {
        this.dx12_unionValid = false;
    }

    @Inject(method = "forEachPictureInPicture(Ljava/util/function/Consumer;)V", at = @At("HEAD"), remap = false)
    private void dx12_invalidateOnForEachPip(CallbackInfo ci) {
        this.dx12_unionValid = false;
    }

    @Inject(
            method = "navigateToAboveHighestElementWithIntersectingBounds(Lnet/minecraft/client/gui/navigation/ScreenRectangle;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_fastNavigate(ScreenRectangle bounds, CallbackInfo ci) {
        if (!this.dx12_unionValid || this.dx12_trackedRoot != this.strata.getLast()) {
            return;
        }
        final int bLeft = bounds.left();
        final int bTop = bounds.top();
        final int bRight = bounds.right();
        final int bBottom = bounds.bottom();

        int depth = this.dx12_maxDepth;
        final Object[] nodes = this.dx12_nodes;
        final boolean[] unionSet = this.dx12_unionSet;
        final int[] unionMinX = this.dx12_unionMinX;
        final int[] unionMaxX = this.dx12_unionMaxX;
        final int[] unionMinY = this.dx12_unionMinY;
        final int[] unionMaxY = this.dx12_unionMaxY;
        Object node = nodes[depth];
        boolean found = false;
        while (true) {
            if (unionSet[depth]
                    && unionMinX[depth] < bRight
                    && unionMaxX[depth] > bLeft
                    && unionMinY[depth] < bBottom
                    && unionMaxY[depth] > bTop) {
                found = dx12_nodeIntersects(node, bLeft, bTop, bRight, bBottom);
            }
            if (found || depth == 0) {
                break;
            }
            depth--;
            node = nodes[depth];
        }
        if (this.dx12_currentDepth != depth) {
            this.dx12_currentDepth = depth;
            DX12_CURRENT_VH.set(this, node);
        }
        if (found) {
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
        if (list == null) {
            cir.setReturnValue(Boolean.FALSE);
            return;
        }
        final int bLeft = bounds.left();
        final int bTop = bounds.top();
        final int bRight = bounds.right();
        final int bBottom = bounds.bottom();
        cir.setReturnValue(dx12_listIntersects(list, bLeft, bTop, bRight, bBottom));
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static boolean dx12_nodeIntersects(Object node, int bLeft, int bTop, int bRight, int bBottom) {
        return dx12_listIntersects((List<? extends ScreenArea>) DX12_ELEMENT_STATES_VH.get(node), bLeft, bTop, bRight, bBottom)
                || dx12_listIntersects((List<? extends ScreenArea>) DX12_ITEM_STATES_VH.get(node), bLeft, bTop, bRight, bBottom)
                || dx12_listIntersects((List<? extends ScreenArea>) DX12_TEXT_STATES_VH.get(node), bLeft, bTop, bRight, bBottom)
                || dx12_listIntersects((List<? extends ScreenArea>) DX12_PIP_STATES_VH.get(node), bLeft, bTop, bRight, bBottom);
    }

    @Unique
    private static boolean dx12_listIntersects(
            List<? extends ScreenArea> list, int bLeft, int bTop, int bRight, int bBottom) {
        if (list == null) {
            return false;
        }
        int i = list.size() - 1;
        if (i < 0) {
            return false;
        }
        for (; i >= 0; i--) {
            ScreenRectangle r = list.get(i).bounds();
            if (r != null
                    && r.left() < bRight
                    && r.right() > bLeft
                    && r.top() < bBottom
                    && r.bottom() > bTop) {
                return true;
            }
        }
        return false;
    }
}
