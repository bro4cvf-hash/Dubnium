package com.xgdt.dx12.entity;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.dx12.PerfClock;
import java.util.function.Supplier;

/**
 * Wave 2E (Polydium MC 26.2 port): fixed-capacity render-thread ring pool for
 * {@link PoseStack.Pose#copy()}.
 *
 * <p>Reuses pre-allocated {@link PoseStack.Pose} slots via {@link PoseStack.Pose#set}
 * and automatically resets the cursor whenever {@link PerfClock#frame} advances or
 * {@link #recycle()} is called. Falls back cleanly (returning {@code null}) when
 * called off the render thread or once capacity is exhausted.
 */
public final class SubmitPosePool {

    public static final int CAPACITY = 4096;

    /**
     * Pure-Java fixed-capacity slot pool backing {@link SubmitPosePool}.
     * Separated from MC/JOML types so unit tests can exercise it directly.
     */
    public static final class SlotPool<T> {
        private final T[] slots;
        private final Supplier<T> factory;
        private int next;
        private long lastFrame = Long.MIN_VALUE;

        @SuppressWarnings("unchecked")
        public SlotPool(int capacity, Supplier<T> factory) {
            if (capacity <= 0) {
                throw new IllegalArgumentException("capacity must be > 0: " + capacity);
            }
            if (factory == null) {
                throw new NullPointerException("factory");
            }
            this.slots = (T[]) new Object[capacity];
            this.factory = factory;
        }

        public int capacity() {
            return slots.length;
        }

        public int used() {
            syncFrame();
            return next;
        }

        /** Borrows the next slot for the current frame, or {@code null} if exhausted. */
        public T borrow() {
            syncFrame();
            if (next >= slots.length) {
                return null;
            }
            int idx = next++;
            T slot = slots[idx];
            if (slot == null) {
                slot = factory.get();
                slots[idx] = slot;
            }
            return slot;
        }

        /** Resets the cursor to 0 for reuse within the next pass/frame. */
        public void recycle() {
            next = 0;
            lastFrame = PerfClock.frame;
        }

        private void syncFrame() {
            long frame = PerfClock.frame;
            if (frame != lastFrame) {
                lastFrame = frame;
                next = 0;
            }
        }
    }

    private static final SlotPool<PoseStack.Pose> POOL =
            new SlotPool<>(CAPACITY, PoseStack.Pose::new);

    private SubmitPosePool() {}

    /**
     * Copies {@code source} into a pooled {@link PoseStack.Pose} on the render thread.
     *
     * @return a pooled copy populated via {@link PoseStack.Pose#set(PoseStack.Pose)},
     *         or {@code null} when off the render thread or past pool capacity.
     */
    public static PoseStack.Pose tryCopy(PoseStack.Pose source) {
        if (source == null || !RenderSystem.isOnRenderThread()) {
            return null;
        }
        PoseStack.Pose slot = POOL.borrow();
        if (slot == null) {
            return null;
        }
        slot.set(source);
        return slot;
    }

    /**
     * Returns a pooled copy of {@code source} when available, or allocates a fresh
     * {@link PoseStack.Pose} populated via {@link PoseStack.Pose#set(PoseStack.Pose)}.
     */
    public static PoseStack.Pose copy(PoseStack.Pose source) {
        PoseStack.Pose pooled = tryCopy(source);
        if (pooled != null) {
            return pooled;
        }
        PoseStack.Pose fresh = new PoseStack.Pose();
        fresh.set(source);
        return fresh;
    }

    /** Explicitly resets the pool cursor to 0. */
    public static void recycle() {
        POOL.recycle();
    }

    /** Returns how many slots have been consumed in the current frame. */
    public static int used() {
        return POOL.used();
    }
}
