package com.xgdt.dx12.cull;

/**
 * Pure math helpers for native MoreCulling-style item frame LOD and back-face content culling.
 *
 * <p>Kept outside {@code com.xgdt.dx12.mixin} so mixin classes can invoke these helpers cleanly
 * and unit tests can exercise them without Minecraft bootstrap.
 */
public final class ItemFrameCullPolicy {

    /**
     * Conservative margin behind the mounting plane before item/map content is skipped.
     * Prevents popping when viewing frames nearly edge-on.
     */
    public static final double BACKFACE_MARGIN = -0.15;

    /** Multiplier beyond {@code lodDist} at which non-outlined, non-map frames drop completely. */
    public static final double FULL_CULL_MULTIPLIER = 1.5;

    private ItemFrameCullPolicy() {}

    /**
     * Returns {@code true} when the camera lies strictly behind a solid item frame's facing plane.
     *
     * <p>The frame plane sits {@code +0.46875} blocks along the frame's outward normal from
     * {@code (frameX, frameY, frameZ)} (matching MC 26.2 {@code ItemFrameRenderer#submit}).
     */
    public static boolean isBehindFramePlane(
        boolean enabled,
        boolean isInvisible,
        double frameX,
        double frameY,
        double frameZ,
        int stepX,
        int stepY,
        int stepZ,
        double camX,
        double camY,
        double camZ
    ) {
        if (!enabled || isInvisible) {
            return false;
        }
        double planeX = frameX + stepX * 0.46875;
        double planeY = frameY + stepY * 0.46875;
        double planeZ = frameZ + stepZ * 0.46875;
        double dot = (camX - planeX) * stepX + (camY - planeY) * stepY + (camZ - planeZ) * stepZ;
        return dot < BACKFACE_MARGIN;
    }

    /**
     * Returns {@code true} when a framed item (non-map) should be omitted at long distance
     * while keeping the frame silhouette visible.
     */
    public static boolean shouldSkipItemLod(boolean enabled, int lodDist, double distSq, boolean hasOutline) {
        if (!enabled || hasOutline) {
            return false;
        }
        double thresh = Math.max(8, lodDist);
        return distSq > thresh * thresh;
    }

    /**
     * Returns {@code true} when an entire distant non-map, non-outlined frame can be skipped.
     */
    public static boolean shouldSkipFrameLod(
        boolean enabled,
        int lodDist,
        double distSq,
        boolean hasMap,
        boolean hasOutline,
        boolean hasNameTag
    ) {
        if (!enabled || hasMap || hasOutline || hasNameTag) {
            return false;
        }
        double thresh = Math.max(8, lodDist) * FULL_CULL_MULTIPLIER;
        return distSq > thresh * thresh;
    }
}
