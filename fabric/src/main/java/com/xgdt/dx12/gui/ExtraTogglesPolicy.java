package com.xgdt.dx12.gui;

/**
 * Pure-Java policy helpers and constants for Wave 7B extra visual toggles.
 * Kept outside {@code com.xgdt.dx12.mixin} so SpongeMixin never rejects direct references
 * to outer classes containing nested {@code @Mixin} classes.
 */
public final class ExtraTogglesPolicy {

    public static final int MIN_BEACON_BEAM_HEIGHT = 32;
    public static final int MAX_BEACON_BEAM_HEIGHT = 512;

    public static final float DISABLED_FOG_DISTANCE = 100_000.0f;

    public static final int DIM_OVERWORLD = 0;
    public static final int DIM_NETHER = 1;
    public static final int DIM_END = 2;
    public static final int DIM_OTHER = 3;

    public static final int FLUID_NONE = 0;
    public static final int FLUID_WATER = 1;
    public static final int FLUID_LAVA = 2;
    public static final int FLUID_POWDER_SNOW = 3;

    public static final int FLAT_GRASS_COLOR = 0x7FB238;
    public static final int FLAT_FOLIAGE_COLOR = 0x59AE30;
    public static final int FLAT_WATER_COLOR = 0x3F76E4;

    private ExtraTogglesPolicy() {
    }

    /** Clamps a user-configured beacon beam maximum height to {@code [32, 512]}. */
    public static int clampBeaconBeamHeight(int height) {
        if (height < MIN_BEACON_BEAM_HEIGHT) {
            return MIN_BEACON_BEAM_HEIGHT;
        }
        if (height > MAX_BEACON_BEAM_HEIGHT) {
            return MAX_BEACON_BEAM_HEIGHT;
        }
        return height;
    }

    /**
     * Computes the visible height for a beacon beam segment starting at {@code yOffset}
     * with nominal {@code segmentHeight} against a clamped {@code maxHeight}.
     * Returns {@code 0} when the segment is completely above {@code maxHeight} or empty.
     */
    public static int computeClampedSegmentHeight(int yOffset, int segmentHeight, int maxHeight) {
        int limit = clampBeaconBeamHeight(maxHeight);
        if (segmentHeight <= 0 || yOffset >= limit) {
            return 0;
        }
        int remaining = limit - Math.max(0, yOffset);
        return Math.min(segmentHeight, remaining);
    }

    /**
     * Evaluates the fog toggle hierarchy:
     * <ol>
     *   <li>If {@code fogMaster} is {@code false}, fog is always disabled.</li>
     *   <li>Submersion fluids (water, lava, powder snow) take precedence over dimension toggles.</li>
     *   <li>Otherwise, the active dimension toggle (overworld, nether, end) decides.</li>
     * </ol>
     */
    public static boolean shouldDisableFog(
        boolean fogMaster,
        boolean fogOverworld,
        boolean fogNether,
        boolean fogEnd,
        boolean fogWater,
        boolean fogLava,
        boolean fogPowderSnow,
        int dimensionKind,
        int fluidKind
    ) {
        if (!fogMaster) {
            return true;
        }
        switch (fluidKind) {
            case FLUID_WATER:
                return !fogWater;
            case FLUID_LAVA:
                return !fogLava;
            case FLUID_POWDER_SNOW:
                return !fogPowderSnow;
            default:
                break;
        }
        switch (dimensionKind) {
            case DIM_OVERWORLD:
                return !fogOverworld;
            case DIM_NETHER:
                return !fogNether;
            case DIM_END:
                return !fogEnd;
            default:
                return false;
        }
    }
}
