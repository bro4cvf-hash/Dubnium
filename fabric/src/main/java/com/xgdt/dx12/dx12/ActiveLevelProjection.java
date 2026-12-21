package com.xgdt.dx12.dx12;

import net.minecraft.client.Camera;
import org.joml.Matrix4f;

/**
 * Holds the active level projection matrix uploaded by {@code GameRenderer.renderLevel}
 * (including {@code bobHurt}, {@code bobView}, portal/nausea warp, and any DLSS jitter).
 *
 * <p>Render-thread only, zero-allocation. GPU-driven world renderers must use
 * {@link #computeViewProj(Camera, Matrix4f)} instead of
 * {@code camera.getViewRotationProjectionMatrix(dst)} so terrain, entities, items,
 * particles, and weather tilt in lockstep with vanilla sky, clouds, and hand rendering.
 */
public final class ActiveLevelProjection {

    private static final Matrix4f PROJ = new Matrix4f();
    private static final Matrix4f VIEW_ROT = new Matrix4f();
    private static boolean active;

    private ActiveLevelProjection() {
    }

    /** Copies {@code projection} into the active slot, or clears if {@code null}. */
    public static void set(Matrix4f projection) {
        if (projection == null) {
            active = false;
            return;
        }
        PROJ.set(projection);
        active = true;
    }

    /** Marks the active level projection as invalid (called on {@code renderLevel} return). */
    public static void clear() {
        active = false;
    }

    /** Returns {@code true} when a level projection matrix is currently captured. */
    public static boolean isActive() {
        return active;
    }

    /** Copies the stored projection matrix into {@code dst}; returns {@code false} if inactive. */
    public static boolean get(Matrix4f dst) {
        if (!active || dst == null) {
            return false;
        }
        dst.set(PROJ);
        return true;
    }

    /**
     * Computes {@code activeProj * camera.viewRotationMatrix} into {@code dst} when active,
     * falling back to {@code camera.getViewRotationProjectionMatrix(dst)} otherwise.
     */
    public static Matrix4f computeViewProj(Camera camera, Matrix4f dst) {
        if (active && camera != null) {
            camera.getViewRotationMatrix(VIEW_ROT);
            return computeViewProj(PROJ, VIEW_ROT, dst);
        }
        return camera.getViewRotationProjectionMatrix(dst);
    }

    /** Pure-Java matrix composition helper ({@code dst = activeProj * viewRot}) for unit tests. */
    public static Matrix4f computeViewProj(Matrix4f activeProj, Matrix4f viewRot, Matrix4f dst) {
        return dst.set(activeProj).mul(viewRot);
    }
}
