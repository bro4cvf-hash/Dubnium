package com.xgdt.dx12.gui.mixinhelp;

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

/**
 * Per-instance union bounding-box tracker and fast intersection helper for
 * {@link GuiRenderState} (Wave 17B). Extracted out of {@code com.xgdt.dx12.mixin.*}
 * to avoid {@code IllegalClassLoadError} and keep the mixin thin.
 */
public final class GuiRenderStateUnionTracker {

    private static final int INITIAL_CAP = 32;

    private static final VarHandle CURRENT_VH;
    private static final VarHandle ELEMENT_STATES_VH;
    private static final VarHandle ITEM_STATES_VH;
    private static final VarHandle TEXT_STATES_VH;
    private static final VarHandle PIP_STATES_VH;
    private static final boolean VH_OK;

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
        CURRENT_VH = currentVh;
        ELEMENT_STATES_VH = elementVh;
        ITEM_STATES_VH = itemVh;
        TEXT_STATES_VH = textVh;
        PIP_STATES_VH = pipVh;
        VH_OK = ok;
    }

    private Object[] nodes;
    private int[] unionMinX;
    private int[] unionMinY;
    private int[] unionMaxX;
    private int[] unionMaxY;
    private boolean[] unionSet;
    private int currentDepth;
    private int maxDepth;
    private Object trackedRoot;
    private boolean unionValid;

    private final GuiDepthBoundsIndex depthIndex = new GuiDepthBoundsIndex();
    private final HudDirtyTracker dirtyTracker = new HudDirtyTracker();

    private void ensureCapacity(int required) {
        if (this.nodes == null) {
            int cap = Math.max(INITIAL_CAP, required);
            this.nodes = new Object[cap];
            this.unionMinX = new int[cap];
            this.unionMinY = new int[cap];
            this.unionMaxX = new int[cap];
            this.unionMaxY = new int[cap];
            this.unionSet = new boolean[cap];
            return;
        }
        int oldCap = this.nodes.length;
        if (required <= oldCap) {
            return;
        }
        int newCap = Math.max(oldCap << 1, required);
        this.nodes = Arrays.copyOf(this.nodes, newCap);
        this.unionMinX = Arrays.copyOf(this.unionMinX, newCap);
        this.unionMinY = Arrays.copyOf(this.unionMinY, newCap);
        this.unionMaxX = Arrays.copyOf(this.unionMaxX, newCap);
        this.unionMaxY = Arrays.copyOf(this.unionMaxY, newCap);
        this.unionSet = Arrays.copyOf(this.unionSet, newCap);
    }

    private void expandUnion(ScreenRectangle bounds) {
        if (bounds == null) {
            return;
        }
        int d = this.currentDepth;
        int left = bounds.left();
        int top = bounds.top();
        int right = bounds.right();
        int bottom = bounds.bottom();
        if (!this.unionSet[d]) {
            this.unionSet[d] = true;
            this.unionMinX[d] = left;
            this.unionMinY[d] = top;
            this.unionMaxX[d] = right;
            this.unionMaxY[d] = bottom;
        } else {
            if (left < this.unionMinX[d]) this.unionMinX[d] = left;
            if (top < this.unionMinY[d]) this.unionMinY[d] = top;
            if (right > this.unionMaxX[d]) this.unionMaxX[d] = right;
            if (bottom > this.unionMaxY[d]) this.unionMaxY[d] = bottom;
        }
        this.depthIndex.addRect(d, left, top, right, bottom);
    }

    public void onReset() {
        this.dirtyTracker.finishFrame(PerfClock.tick, false);
        this.unionValid = false;
    }

    public void onNextStratum(GuiRenderState state) {
        this.dirtyTracker.recordStratum();
        if (!VH_OK || SharedConstants.DEBUG_RENDER_UI_LAYERING_RECTANGLES) {
            this.unionValid = false;
            return;
        }
        ensureCapacity(1);
        Object root = CURRENT_VH.get(state);
        this.trackedRoot = root;
        this.currentDepth = 0;
        this.maxDepth = 0;
        this.nodes[0] = root;
        this.unionSet[0] = false;
        this.depthIndex.resetDepth(0);
        this.unionValid = true;
    }

    public void onUp(GuiRenderState state) {
        if (!this.unionValid) {
            return;
        }
        int d = ++this.currentDepth;
        ensureCapacity(d + 1);
        if (d > this.maxDepth) {
            this.maxDepth = d;
            this.unionSet[d] = false;
            this.depthIndex.resetDepth(d);
            this.nodes[d] = CURRENT_VH.get(state);
        }
    }

    public void onAddElementBounds(ScreenRectangle bounds) {
        if (bounds != null) {
            this.dirtyTracker.recordBounds(bounds.left(), bounds.top(), bounds.right(), bounds.bottom());
        } else {
            this.dirtyTracker.recordNullElement();
        }
        if (!this.unionValid) {
            return;
        }
        if (SharedConstants.DEBUG_RENDER_UI_LAYERING_RECTANGLES) {
            this.unionValid = false;
            return;
        }
        expandUnion(bounds);
    }

    public void onAddBlit(BlitRenderState state) {
        if (state != null) {
            ScreenRectangle bounds = state.bounds();
            if (bounds != null) {
                this.dirtyTracker.recordBounds(bounds.left(), bounds.top(), bounds.right(), bounds.bottom());
            } else {
                this.dirtyTracker.recordNullElement();
            }
            if (this.unionValid) {
                expandUnion(bounds);
            }
        }
    }

    public void invalidateUnion() {
        this.unionValid = false;
    }

    /**
     * Fast-path for {@code GuiRenderState.navigateToAboveHighestElementWithIntersectingBounds}.
     *
     * @return {@code 0} to fall back to vanilla, {@code 1} if handled without {@code up()},
     *         or {@code 2} if handled and the caller must invoke {@code state.up()}.
     */
    public int tryFastNavigate(GuiRenderState state, Object lastStratum, ScreenRectangle bounds) {
        if (!this.unionValid || this.trackedRoot != lastStratum) {
            return 0;
        }
        final int bLeft = bounds.left();
        final int bTop = bounds.top();
        final int bRight = bounds.right();
        final int bBottom = bounds.bottom();

        int depth = this.maxDepth;
        final Object[] localNodes = this.nodes;
        final boolean[] localUnionSet = this.unionSet;
        final int[] localUnionMinX = this.unionMinX;
        final int[] localUnionMaxX = this.unionMaxX;
        final int[] localUnionMinY = this.unionMinY;
        final int[] localUnionMaxY = this.unionMaxY;
        final GuiDepthBoundsIndex localIndex = this.depthIndex;
        Object node = localNodes[depth];
        boolean found = false;
        while (true) {
            if (localUnionSet[depth]
                    && localUnionMinX[depth] < bRight
                    && localUnionMaxX[depth] > bLeft
                    && localUnionMinY[depth] < bBottom
                    && localUnionMaxY[depth] > bTop) {
                found = localIndex.intersectsDepth(depth, bLeft, bTop, bRight, bBottom);
            }
            if (found || depth == 0) {
                break;
            }
            depth--;
            node = localNodes[depth];
        }
        if (this.currentDepth != depth) {
            this.currentDepth = depth;
            CURRENT_VH.set(state, node);
        }
        return found ? 2 : 1;
    }

    public static boolean hasIntersection(ScreenRectangle bounds, List<? extends ScreenArea> list) {
        if (list == null) {
            return false;
        }
        return listIntersects(list, bounds.left(), bounds.top(), bounds.right(), bounds.bottom());
    }

    @SuppressWarnings("unchecked")
    private static boolean nodeIntersects(Object node, int bLeft, int bTop, int bRight, int bBottom) {
        return listIntersects((List<? extends ScreenArea>) ELEMENT_STATES_VH.get(node), bLeft, bTop, bRight, bBottom)
                || listIntersects((List<? extends ScreenArea>) ITEM_STATES_VH.get(node), bLeft, bTop, bRight, bBottom)
                || listIntersects((List<? extends ScreenArea>) TEXT_STATES_VH.get(node), bLeft, bTop, bRight, bBottom)
                || listIntersects((List<? extends ScreenArea>) PIP_STATES_VH.get(node), bLeft, bTop, bRight, bBottom);
    }

    private static boolean listIntersects(
            List<? extends ScreenArea> list, int bLeft, int bTop, int bRight, int bBottom) {
        if (list == null) {
            return false;
        }
        final int size = list.size();
        for (int i = size - 1; i >= 0; i--) {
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
