package com.xgdt.dx12.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import org.joml.Matrix3x2fStack;

/**
 * Phase 6B: Single-slot render-thread checkout pool for {@link Matrix3x2fStack}(16) used by
 * {@code GuiGraphicsExtractor} during {@code Gui.extractRenderState}.
 *
 * <p>Guarantees zero aliasing: if a second {@code GuiGraphicsExtractor} is constructed while
 * the slot is checked out (or outside the {@code Gui.extractRenderState} scope, or off the
 * render thread), a fresh {@link Matrix3x2fStack} is allocated instead.
 */
public final class GuiPosePool {
    private static final int DEFAULT_STACK_SIZE = 16;
    private static Matrix3x2fStack scratch;
    private static boolean inGuiScope;
    private static boolean checkedOut;

    private GuiPosePool() {}

    public static void enterGuiScope() {
        if (RenderSystem.isOnRenderThread()) {
            inGuiScope = true;
            checkedOut = false;
        }
    }

    public static void exitGuiScope() {
        if (RenderSystem.isOnRenderThread()) {
            inGuiScope = false;
            checkedOut = false;
        }
    }

    public static Matrix3x2fStack acquire(int size) {
        if (size == DEFAULT_STACK_SIZE
                && inGuiScope
                && !checkedOut
                && RenderSystem.isOnRenderThread()) {
            checkedOut = true;
            Matrix3x2fStack stack = scratch;
            if (stack == null) {
                stack = new Matrix3x2fStack(DEFAULT_STACK_SIZE);
                scratch = stack;
            } else {
                stack.clear();
                stack.identity();
            }
            return stack;
        }
        return new Matrix3x2fStack(size);
    }
}
