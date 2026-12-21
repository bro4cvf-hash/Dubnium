package com.xgdt.dx12.texture.mixinhelp;

/**
 * Pure-Java configuration and slice-math helper for staggering GPU animated
 * texture atlas dispatches across multiple render frames.
 *
 * <p>Controlled via {@code -Ddx12.animTexStaggerFrames=N} (default {@code 4},
 * clamped to {@code 1..8}; {@code 1} disables staggering).
 */
public final class AnimTexStagger {

    public static final int MIN_FRAMES = 1;
    public static final int MAX_FRAMES = 8;
    public static final int DEFAULT_FRAMES =
        resolveFrames(System.getProperty("dx12.animTexStaggerFrames"), 4);

    private AnimTexStagger() {
    }

    public static int resolveFrames(String prop, int fallback) {
        int clampedFallback = clampFrames(fallback);
        if (prop == null || prop.isBlank()) {
            return clampedFallback;
        }
        try {
            return clampFrames(Integer.parseInt(prop.trim()));
        } catch (NumberFormatException ignored) {
            return clampedFallback;
        }
    }

    public static int clampFrames(int frames) {
        if (frames < MIN_FRAMES) {
            return MIN_FRAMES;
        }
        return Math.min(frames, MAX_FRAMES);
    }

    public static boolean shouldStagger(int totalDirty, int frames) {
        return frames > 1 && totalDirty > frames;
    }

    public static int computeSliceCount(int totalDirty, int frames) {
        if (totalDirty <= 0) {
            return 0;
        }
        int clamped = clampFrames(frames);
        if (clamped <= 1 || totalDirty <= clamped) {
            return totalDirty;
        }
        return (totalDirty + clamped - 1) / clamped;
    }

    public static int nextSliceEnd(int cursor, int sliceSize, int total) {
        if (total <= 0 || cursor >= total) {
            return total;
        }
        if (sliceSize <= 0) {
            return total;
        }
        long end = (long) cursor + (long) sliceSize;
        return end >= total ? total : (int) end;
    }
}
