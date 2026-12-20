package com.xgdt.dx12.particle;

import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.Map;

/**
 * Runtime configuration and gating for the GPU-driven instanced quad particle renderer.
 */
public final class GpuParticleConfig {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuParticles", "true"));
    public static final int MAX_PARTICLES =
        Math.max(1024, Integer.getInteger("dx12.gpuParticlesMax", 65536));

    private static final boolean HAS_DIAG_OVERRIDE = detectDiagOverride();

    private GpuParticleConfig() {}

    public static boolean shouldUseGpuParticles() {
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
