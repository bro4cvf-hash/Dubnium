package com.xgdt.dx12.terrain;

/**
 * Holds the effective terrain fog end distance captured from {@code FogRenderer.setupFog}
 * for conservative GPU terrain fog-occlusion culling.
 *
 * <p>Culling is only allowed when {@code renderDistanceEnd} is finite, positive, and strictly
 * below {@code 4096.0f}, automatically disabling itself when fog toggles turn fog off
 * ({@code 100_000.0f}) or when LOD extends the fog plane ({@code >= 4096.0f}).
 */
public final class GpuTerrainFogState {
    private static final float MAX_CULL_FOG_END = 4096.0f;

    private static volatile float effectiveFogEnd = 0.0f;
    private static volatile boolean fogCullAllowed = false;

    private GpuTerrainFogState() {}

    public static void updateFromFogData(float renderDistanceEnd) {
        if (Float.isFinite(renderDistanceEnd) && renderDistanceEnd > 0.0f && renderDistanceEnd < MAX_CULL_FOG_END) {
            effectiveFogEnd = renderDistanceEnd;
            fogCullAllowed = true;
        } else {
            reset();
        }
    }

    public static void reset() {
        effectiveFogEnd = 0.0f;
        fogCullAllowed = false;
    }

    public static float getEffectiveFogEnd() {
        return effectiveFogEnd;
    }

    public static boolean isFogCullAllowed() {
        return fogCullAllowed;
    }
}
