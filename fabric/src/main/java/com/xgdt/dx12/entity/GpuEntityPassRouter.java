package com.xgdt.dx12.entity;

/**
 * Pure, Minecraft-free pass routing and flag constants for GPU-driven entity rendering.
 * Shared as the single source of truth by {@link GpuEntityManager} and unit tests.
 */
public final class GpuEntityPassRouter {
    public static final int PASS_SOLID = 0;
    public static final int PASS_CUTOUT = 1;
    public static final int PASS_TRANSLUCENT = 2;
    public static final int PASS_GLINT = 3;
    public static final int PASS_DECAL = 4;
    public static final int PASS_CUTOUT_CULL = 5;
    public static final int PASS_OUTLINE_NO_CULL = 6;
    public static final int PASS_COUNT = 7;

    public static final int FLAG_CUTOUT_DISCARD = 1;
    public static final int FLAG_NO_BACKFACE_CULL = 1 << 1;
    public static final int FLAG_EMISSIVE = 1 << 2;
    public static final int FLAG_TRANSLUCENT = 1 << 3;
    public static final int FLAG_SPRITE_UV = 1 << 4;
    public static final int FLAG_DEPTH_BIAS = 1 << 5;
    public static final int FLAG_GLINT = 1 << 6;
    public static final int FLAG_ARMOR_GLINT = 1 << 7;
    public static final int FLAG_OUTLINE = 1 << 8;

    private GpuEntityPassRouter() {}

    /**
     * Routes an entity part instance to its target render pass.
     *
     * @param flags bitmask of {@code FLAG_*} constants
     * @param cutoutCullFix when {@code true}, routes culled cutout geometry to {@link #PASS_CUTOUT_CULL};
     *                      when {@code false}, keeps legacy routing to {@link #PASS_CUTOUT} for A/B testing
     */
    public static int resolvePass(int flags, boolean cutoutCullFix) {
        if ((flags & FLAG_OUTLINE) != 0) {
            return PASS_OUTLINE_NO_CULL;
        }
        if ((flags & FLAG_GLINT) != 0) {
            return PASS_GLINT;
        }
        if ((flags & FLAG_DEPTH_BIAS) != 0) {
            return PASS_DECAL;
        }
        if ((flags & FLAG_TRANSLUCENT) != 0) {
            return PASS_TRANSLUCENT;
        }
        if (cutoutCullFix) {
            if ((flags & FLAG_CUTOUT_DISCARD) != 0) {
                return ((flags & FLAG_NO_BACKFACE_CULL) != 0) ? PASS_CUTOUT : PASS_CUTOUT_CULL;
            }
            return ((flags & FLAG_NO_BACKFACE_CULL) != 0) ? PASS_CUTOUT : PASS_SOLID;
        }
        return ((flags & (FLAG_CUTOUT_DISCARD | FLAG_NO_BACKFACE_CULL)) != 0) ? PASS_CUTOUT : PASS_SOLID;
    }
}
