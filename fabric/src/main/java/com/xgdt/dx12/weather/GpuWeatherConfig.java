package com.xgdt.dx12.weather;

import com.xgdt.dx12.dx12.Dx12ShaderCompiler;
import com.xgdt.dx12.shaderpack.ShaderPackManager;

/**
 * Runtime configuration and gating for the GPU-driven instanced weather renderer.
 */
public final class GpuWeatherConfig {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuWeather", "true"));
    public static final int MAX_COLUMNS =
        Math.max(256, Integer.getInteger("dx12.gpuWeatherMax", 4096));

    private static final boolean HAS_DIAG_OVERRIDE = Dx12ShaderCompiler.hasAnyDiagOverride();

    private GpuWeatherConfig() {}

    public static boolean shouldUseGpuWeather() {
        if (!ENABLED || HAS_DIAG_OVERRIDE) {
            return false;
        }
        try {
            return ShaderPackManager.getInstance().allowsRasterGpuEngines();
        } catch (Throwable ignored) {
            return true;
        }
    }
}
