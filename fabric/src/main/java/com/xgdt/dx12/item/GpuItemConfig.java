package com.xgdt.dx12.item;

import com.xgdt.dx12.dx12.Dx12ShaderCompiler;
import com.xgdt.dx12.shaderpack.ShaderPackManager;

/**
 * Runtime configuration and gating for the GPU-driven instanced item renderer.
 */
public final class GpuItemConfig {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuItems", "true"));
    public static final int MAX_ARENA_VERTICES =
        Math.max(4096, Integer.getInteger("dx12.gpuItemsMaxVerts", 524288));
    public static final int MAX_ARENA_INDICES =
        Math.max(8192, Integer.getInteger("dx12.gpuItemsMaxIndices", 1048576));
    public static final int MAX_INSTANCES =
        Math.max(256, Integer.getInteger("dx12.gpuItemsMaxInstances", 32768));

    private static final boolean HAS_DIAG_OVERRIDE = Dx12ShaderCompiler.hasAnyDiagOverride();

    private GpuItemConfig() {}

    public static boolean shouldUseGpuItems() {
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
