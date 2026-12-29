package com.xgdt.dx12.gui;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.xgdt.dx12.config.Dx12Config;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;

/**
 * Wave 3B: Batches consecutive {@link ColoredRectangleRenderState} bars emitted during
 * {@code AbstractDebugChart#extractRenderState} into a single {@link Merged}
 * {@link GuiElementRenderState} with union {@link ScreenRectangle} bounds.
 *
 * <p>Core compatibility, union-bounds, and batching logic lives in pure-Java helpers
 * ({@link Bounds}, {@link Batch}, {@link #isCompatible}) so unit tests can exercise them
 * without initializing Minecraft classes.
 */
public final class DebugChartMerge {

    /**
     * Implemented by {@code DebugChartMergeMixin} on {@link GuiRenderState} to allow
     * {@code AbstractDebugChart} exit hooks to flush without extra allocations.
     */
    public interface FlushableState {
        void dx12_flushDebugChartBatch();
    }

    /** Pure-Java axis-aligned screen bounds {@code [left, right) x [top, bottom)}. */
    public record Bounds(int left, int top, int right, int bottom) {
        public static Bounds union(Bounds a, Bounds b) {
            if (a == null) {
                return b;
            }
            if (b == null) {
                return a;
            }
            return new Bounds(
                    Math.min(a.left, b.left),
                    Math.min(a.top, b.top),
                    Math.max(a.right, b.right),
                    Math.max(a.bottom, b.bottom));
        }

        public int width() {
            return this.right - this.left;
        }

        public int height() {
            return this.bottom - this.top;
        }
    }

    /**
     * Pure-Java batch accumulator for consecutive rectangles sharing pipeline identity,
     * texture setup, and scissor area.
     */
    public static final class Batch<T> {
        private final ArrayList<T> items = new ArrayList<>(64);
        private Object pipeline;
        private Object textureSetup;
        private Object scissorArea;
        private int minX;
        private int minY;
        private int maxX;
        private int maxY;

        /**
         * Attempts to append {@code item} to the current batch.
         *
         * @return {@code true} if the batch was empty or compatible and accepted the item;
         *         {@code false} if the caller must flush the existing batch first.
         */
        public boolean offer(
                T item,
                Object pipeline,
                Object textureSetup,
                Object scissorArea,
                int left,
                int top,
                int right,
                int bottom) {
            if (this.items.isEmpty()) {
                this.pipeline = pipeline;
                this.textureSetup = textureSetup;
                this.scissorArea = scissorArea;
                this.minX = left;
                this.minY = top;
                this.maxX = right;
                this.maxY = bottom;
                this.items.add(item);
                return true;
            }
            if (!isCompatible(
                    this.pipeline, this.textureSetup, this.scissorArea,
                    pipeline, textureSetup, scissorArea)) {
                return false;
            }
            if (left < this.minX) this.minX = left;
            if (top < this.minY) this.minY = top;
            if (right > this.maxX) this.maxX = right;
            if (bottom > this.maxY) this.maxY = bottom;
            this.items.add(item);
            return true;
        }

        public boolean isEmpty() {
            return this.items.isEmpty();
        }

        public int size() {
            return this.items.size();
        }

        public T get(int index) {
            return this.items.get(index);
        }

        public Object pipeline() {
            return this.pipeline;
        }

        public Object textureSetup() {
            return this.textureSetup;
        }

        public Object scissorArea() {
            return this.scissorArea;
        }

        public Bounds unionBounds() {
            if (this.items.isEmpty()) {
                return null;
            }
            return new Bounds(this.minX, this.minY, this.maxX, this.maxY);
        }

        /**
         * Drains the batch into {@code consumer} (passing the list snapshot) and resets it.
         * Returns the union bounds of the drained items, or {@code null} if empty.
         */
        public Bounds flush(Consumer<List<T>> consumer) {
            if (this.items.isEmpty()) {
                return null;
            }
            Bounds union = new Bounds(this.minX, this.minY, this.maxX, this.maxY);
            if (consumer != null) {
                consumer.accept(new ArrayList<>(this.items));
            }
            clear();
            return union;
        }

        public void clear() {
            this.items.clear();
            this.pipeline = null;
            this.textureSetup = null;
            this.scissorArea = null;
            this.minX = 0;
            this.minY = 0;
            this.maxX = 0;
            this.maxY = 0;
        }
    }

    /**
     * Merged {@link GuiElementRenderState} emitting multiple consecutive
     * {@link ColoredRectangleRenderState} bars with shared pipeline, texture setup, and scissor.
     */
    public static final class Merged implements GuiElementRenderState {
        private final RenderPipeline pipeline;
        private final TextureSetup textureSetup;
        private final ScreenRectangle scissorArea;
        private final ScreenRectangle bounds;
        private final ColoredRectangleRenderState[] elements;

        public Merged(
                RenderPipeline pipeline,
                TextureSetup textureSetup,
                ScreenRectangle scissorArea,
                ScreenRectangle bounds,
                ColoredRectangleRenderState[] elements) {
            this.pipeline = pipeline;
            this.textureSetup = textureSetup;
            this.scissorArea = scissorArea;
            this.bounds = bounds;
            this.elements = elements;
        }

        @Override
        public void buildVertices(VertexConsumer consumer) {
            ColoredRectangleRenderState[] arr = this.elements;
            for (int i = 0, len = arr.length; i < len; i++) {
                arr[i].buildVertices(consumer);
            }
        }

        @Override
        public RenderPipeline pipeline() {
            return this.pipeline;
        }

        @Override
        public TextureSetup textureSetup() {
            return this.textureSetup;
        }

        @Override
        public ScreenRectangle scissorArea() {
            return this.scissorArea;
        }

        @Override
        public ScreenRectangle bounds() {
            return this.bounds;
        }

        public int elementCount() {
            return this.elements.length;
        }
    }

    private static final class Scope {
        GuiRenderState activeState;
        int depth;
    }

    private static final ThreadLocal<Scope> SCOPE = ThreadLocal.withInitial(Scope::new);

    private DebugChartMerge() {}

    /**
     * Compatibility rule for merging consecutive colored rectangles:
     * pipeline must match by identity ({@code ==}), while texture setup and scissor area
     * must match by {@link Objects#equals}.
     */
    public static boolean isCompatible(
            Object pipelineA,
            Object textureSetupA,
            Object scissorAreaA,
            Object pipelineB,
            Object textureSetupB,
            Object scissorAreaB) {
        return pipelineA == pipelineB
                && Objects.equals(textureSetupA, textureSetupB)
                && Objects.equals(scissorAreaA, scissorAreaB);
    }

    /** Marks entry into {@code AbstractDebugChart#extractRenderState}. */
    public static void enter(GuiRenderState state) {
        if (state == null || !Dx12Config.getInstance().isDebugChartMerge()) {
            return;
        }
        Scope scope = SCOPE.get();
        if (scope.depth == 0) {
            scope.activeState = state;
            scope.depth = 1;
        } else if (scope.activeState == state) {
            scope.depth++;
        } else {
            flushIfPossible(scope.activeState);
            scope.activeState = state;
            scope.depth++;
        }
    }

    /** Flushes any pending batch and marks exit from {@code AbstractDebugChart#extractRenderState}. */
    public static void exit(GuiRenderState state) {
        flushIfPossible(state);
        Scope scope = SCOPE.get();
        if (scope.depth > 0) {
            scope.depth--;
            if (scope.depth == 0) {
                scope.activeState = null;
            }
        }
    }

    /** Returns {@code true} while batching is active for the given {@link GuiRenderState}. */
    public static boolean isActive(GuiRenderState state) {
        if (state == null) {
            return false;
        }
        Scope scope = SCOPE.get();
        return scope.depth > 0
                && scope.activeState == state
                && Dx12Config.getInstance().isDebugChartMerge();
    }

    /**
     * Drains {@code batch} into a {@link GuiElementRenderState}: returns the original
     * {@link ColoredRectangleRenderState} when only one bar was buffered, or a {@link Merged}
     * wrapper with union {@link ScreenRectangle} bounds when two or more were buffered.
     */
    public static GuiElementRenderState drainToRenderState(Batch<ColoredRectangleRenderState> batch) {
        int size = batch.size();
        if (size == 0) {
            return null;
        }
        if (size == 1) {
            ColoredRectangleRenderState single = batch.get(0);
            batch.clear();
            return single;
        }
        Bounds union = batch.unionBounds();
        RenderPipeline pipeline = (RenderPipeline) batch.pipeline();
        TextureSetup textureSetup = (TextureSetup) batch.textureSetup();
        ScreenRectangle scissor = (ScreenRectangle) batch.scissorArea();
        ColoredRectangleRenderState[] arr = new ColoredRectangleRenderState[size];
        for (int i = 0; i < size; i++) {
            arr[i] = batch.get(i);
        }
        batch.clear();
        ScreenRectangle unionRect = new ScreenRectangle(
                union.left(), union.top(), union.width(), union.height());
        return new Merged(pipeline, textureSetup, scissor, unionRect, arr);
    }

    private static void flushIfPossible(GuiRenderState state) {
        if (state instanceof FlushableState flushable) {
            flushable.dx12_flushDebugChartBatch();
        }
    }
}
