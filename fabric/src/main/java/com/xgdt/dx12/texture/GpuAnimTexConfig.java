package com.xgdt.dx12.texture;

import com.xgdt.dx12.dx12.Dx12ShaderCompiler;
import com.xgdt.dx12.shaderpack.ShaderPackManager;

/**
 * Runtime configuration and gating for GPU compute animated texture atlas updates.
 */
public final class GpuAnimTexConfig {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuAnimTex", "true"));

    private static final boolean HAS_DIAG_OVERRIDE = Dx12ShaderCompiler.hasAnyDiagOverride();

    private GpuAnimTexConfig() {}

    public static boolean shouldUseGpuAnimTex() {
        if (!ENABLED || HAS_DIAG_OVERRIDE) {
            return false;
        }
        try {
            ShaderPackManager mgr = ShaderPackManager.getInstance();
            return !mgr.isEnabled() || (ShaderPackManager.GPU_ENGINES_WITH_RASTER_SHADERPACKS && !mgr.hasRaytracePass());
        } catch (Throwable ignored) {
            return true;
        }
    }
}
