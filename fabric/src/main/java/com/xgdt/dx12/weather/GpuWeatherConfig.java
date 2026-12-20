package com.xgdt.dx12.weather;

import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.Map;

/**
 * Runtime configuration and gating for the GPU-driven instanced weather renderer.
 */
public final class GpuWeatherConfig {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuWeather", "true"));
    public static final int MAX_COLUMNS =
        Math.max(256, Integer.getInteger("dx12.gpuWeatherMax", 4096));

    private static final boolean HAS_DIAG_OVERRIDE = detectDiagOverride();

    private GpuWeatherConfig() {}

    public static boolean shouldUseGpuWeather() {
        if (!ENABLED || HAS_DIAG_OVERRIDE) {
            return false;
        }
        try {
            return !ShaderPackManager.getInstance().isEnabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean detectDiagOverride() {
        for (Map.Entry<String, String> entry : System.getenv().entrySet()) {
            String key = entry.getKey();
            if (key != null && key.startsWith("DX12_DIAG_") && "1".equals(entry.getValue())) {
                return true;
            }
        }
        return false;
    }
}
