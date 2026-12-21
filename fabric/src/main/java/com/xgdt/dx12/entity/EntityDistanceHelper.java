package com.xgdt.dx12.entity;

/**
 * Pure math and formatting helpers mapping vanilla {@code entityDistanceScaling}
 * directly to the player's selected render distance in chunks.
 *
 * <p>Vanilla computes {@code viewScale = clamp(renderDist / 8.0, 1.0, 2.5) * scaling},
 * and {@link net.minecraft.world.entity.Entity#shouldRenderAtSqrDistance} uses
 * {@code boxSize * 64.0 * viewScale}. At 8 chunks and 100%, that yields only 64 blocks
 * (4 chunks) instead of 128 blocks (8 chunks).
 *
 * <p>With {@code viewScale = (renderDist / 4.0) * scaling}, a standard 1.0-size entity
 * renders up to {@code 64.0 * (renderDist / 4.0) * scaling = renderDist * 16.0 * scaling}
 * blocks, so 100% equals {@code renderDist} chunks and 50% equals {@code renderDist / 2} chunks.
 */
public final class EntityDistanceHelper {
    private static final double VANILLA_BASE_BLOCKS = 64.0;
    private static final double BLOCKS_PER_CHUNK = 16.0;
    private static final double CHUNKS_PER_UNIT_SCALE = VANILLA_BASE_BLOCKS / BLOCKS_PER_CHUNK; // 4.0

    private EntityDistanceHelper() {
    }

    /**
     * Computes {@code Entity.viewScale} so that {@code scaling = 1.0} (100%) equals
     * {@code effectiveRenderDistanceChunks} chunks for a standard 1.0-size entity.
     */
    public static double computeViewScale(int effectiveRenderDistanceChunks, double entityDistanceScaling) {
        int chunks = Math.max(1, effectiveRenderDistanceChunks);
        double scale = Math.max(0.0, entityDistanceScaling);
        return (chunks / CHUNKS_PER_UNIT_SCALE) * scale;
    }

    /**
     * Returns the effective entity render distance in chunks for a standard 1.0-size entity.
     */
    public static double computeDistanceChunks(int effectiveRenderDistanceChunks, double entityDistanceScaling) {
        return Math.max(1, effectiveRenderDistanceChunks) * Math.max(0.0, entityDistanceScaling);
    }

    /**
     * Formats the option slider value as e.g. {@code 100% (8 chunks)} or {@code 50% (4.5 chunks)}.
     */
    public static String formatOptionValue(double entityDistanceScaling, int effectiveRenderDistanceChunks) {
        long pct = Math.round(entityDistanceScaling * 100.0);
        double chunks = computeDistanceChunks(effectiveRenderDistanceChunks, entityDistanceScaling);
        String chunkText = formatChunkCount(chunks);
        String unit = (Math.abs(chunks - 1.0) < 0.05) ? " chunk" : " chunks";
        return pct + "% (" + chunkText + unit + ")";
    }

    private static String formatChunkCount(double chunks) {
        double rounded = Math.rint(chunks);
        if (Math.abs(chunks - rounded) < 0.05) {
            return Long.toString((long) rounded);
        }
        return String.format(java.util.Locale.ROOT, "%.1f", chunks);
    }
}
