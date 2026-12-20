package com.xgdt.dx12.item;

import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.Map;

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

    private static final boolean HAS_DIAG_OVERRIDE = detectDiagOverride();

    private GpuItemConfig() {}

    public static boolean shouldUseGpuItems() {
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
