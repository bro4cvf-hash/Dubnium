package com.xgdt.dx12.entity;

import net.minecraft.world.entity.Entity;

/**
 * Pure distance pre-check helpers for {@code EntityShouldRenderFastMixin}.
 *
 * <p>Allows {@code EntityRenderDispatcher#shouldRender} to fast-reject
 * out-of-range vanilla entities without touching {@code getRenderer(entity)}'s
 * map lookup or calling {@code AABB#getSize()} every frame.
 *
 * <p>Any entity class that overrides {@code shouldRender(double,double,double)}
 * or {@code shouldRenderAtSqrDistance(double)}, any non-vanilla class (which
 * might have a custom renderer overriding {@code shouldRender}), and the 3
 * vanilla entities whose renderers can return {@code true} even when
 * {@code super.shouldRender} returns {@code false} ({@code EndCrystal},
 * {@code Guardian}, {@code Shulker}) are excluded so behavior stays 100%
 * faithful.
 */
public final class EntityRenderDistCache {
    private static final double BASE_RENDER_DIST_MULT = 64.0;
    private static final double THIRD = 1.0 / 3.0;
    /** Tiny conservative margin so dimension-based boxSize never falsely culls at 1 ULP. */
    private static final double SAFETY_SCALE = 1.001;

    private static final ClassValue<Boolean> ELIGIBLE_CACHE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> cls) {
            String name = cls.getName();
            if (!name.startsWith("net.minecraft.world.entity.")) {
                return Boolean.FALSE;
            }
            try {
                Class<?> srDecl = cls.getMethod("shouldRender", double.class, double.class, double.class)
                    .getDeclaringClass();
                if (srDecl != Entity.class) {
                    return Boolean.FALSE;
                }
                Class<?> sqrDecl = cls.getMethod("shouldRenderAtSqrDistance", double.class)
                    .getDeclaringClass();
                if (sqrDecl != Entity.class) {
                    return Boolean.FALSE;
                }
            } catch (NoSuchMethodException | SecurityException e) {
                return Boolean.FALSE;
            }
            return Boolean.TRUE;
        }
    };

    private EntityRenderDistCache() {
    }

    /**
     * Returns {@code true} if {@code cls} is a vanilla {@link Entity} subclass
     * that inherits both {@code shouldRender(double,double,double)} and
     * {@code shouldRenderAtSqrDistance(double)} directly from {@link Entity}.
     */
    public static boolean isEligibleVanillaClass(Class<?> cls) {
        return ELIGIBLE_CACHE.get(cls);
    }

    /**
     * Computes the vanilla {@code AABB#getSize()} equivalent from entity width
     * and height without reading or allocating an {@code AABB}.
     */
    public static double computeBoxSizeFromDims(double width, double height) {
        return (width + height + width) * THIRD;
    }

    /**
     * Returns {@code true} if an entity with {@code boxSize} is within vanilla
     * render distance from the camera (including a tiny conservative margin).
     */
    public static boolean isWithinRenderDistance(
            double dx,
            double dy,
            double dz,
            double boxSize,
            double viewScale) {
        double size = Double.isNaN(boxSize) ? 1.0 : boxSize;
        double limit = size * BASE_RENDER_DIST_MULT * viewScale * SAFETY_SCALE;
        return (dx * dx + dy * dy + dz * dz) < (limit * limit);
    }

    /**
     * Returns {@code true} if an eligible entity at {@code (ex, ey, ez)} is
     * strictly beyond its vanilla render distance threshold from
     * {@code (camX, camY, camZ)} and can safely be skipped.
     */
    public static boolean canSkipOutOfRange(
            double ex,
            double ey,
            double ez,
            double camX,
            double camY,
            double camZ,
            double width,
            double height,
            double viewScale) {
        double dx = ex - camX;
        double dy = ey - camY;
        double dz = ez - camZ;
        double boxSize = computeBoxSizeFromDims(width, height);
        return !isWithinRenderDistance(dx, dy, dz, boxSize, viewScale);
    }
}
