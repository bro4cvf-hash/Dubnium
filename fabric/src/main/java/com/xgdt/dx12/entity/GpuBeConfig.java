package com.xgdt.dx12.entity;

import com.xgdt.dx12.shaderpack.ShaderPackManager;

/**
 * Runtime configuration flags for the dedicated native D3D12 static block-entity engine.
 */
public final class GpuBeConfig {
    public static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("dx12.gpuBeEngine", "true"));
    public static final boolean HIZ_ENABLED =
            Boolean.parseBoolean(System.getProperty("dx12.gpuBeHiZ", "true"));
    public static final int MAX_INSTANCES =
            parseIntBounded("dx12.gpuBeMaxInstances", 262144, 1024, 4194304);
    public static final float MAX_DIST_BLOCKS =
            parseFloatMin("dx12.gpuBeMaxDist", 0.0f, 0.0f);

    private GpuBeConfig() {}

    public static boolean shouldUseGpuBe() {
        if (!ENABLED) {
            return false;
        }
        try {
            return ShaderPackManager.getInstance().allowsRasterGpuEngines();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static int parseIntBounded(String key, int fallback, int min, int max) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isEmpty()) {
            return fallback;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, v));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static float parseFloatMin(String key, float fallback, float min) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isEmpty()) {
            return fallback;
        }
        try {
            float v = Float.parseFloat(raw.trim());
            return Float.isFinite(v) && v >= min ? v : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
