package com.xgdt.dx12.particle;

import com.xgdt.dx12.dx12.Dx12ShaderCompiler;
import com.xgdt.dx12.shaderpack.ShaderPackManager;

/**
 * Runtime configuration and gating for the GPU-driven instanced quad particle renderer.
 */
public final class GpuParticleConfig {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuParticles", "true"));
    public static final int MAX_PARTICLES =
        Math.max(1024, Integer.getInteger("dx12.gpuParticlesMax", 65536));

    private static final boolean HAS_DIAG_OVERRIDE = Dx12ShaderCompiler.hasAnyDiagOverride();

    private GpuParticleConfig() {}

    public static boolean shouldUseGpuParticles() {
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
