package com.xgdt.dx12.entity;

import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.Map;

/**
 * Runtime configuration and gating for the GPU-driven instanced entity renderer.
 */
public final class GpuEntityConfig {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuEntities", "true"));
    public static final int MAX_ARENA_VERTICES =
        Math.max(4096, Integer.getInteger("dx12.gpuEntitiesMaxVerts", 1048576));
    public static final int MAX_ARENA_INDICES =
        Math.max(8192, Integer.getInteger("dx12.gpuEntitiesMaxIndices", 2097152));
    public static final int MAX_INSTANCES =
        Math.max(256, Integer.getInteger("dx12.gpuEntitiesMaxInstances", 65536));
    public static final int MAX_SHADOWS =
        Math.max(64, Integer.getInteger("dx12.gpuEntitiesMaxShadows", 8192));

    /** Max bindless skin descriptor slots managed by native renderer. */
    public static final int MAX_SKIN_SLOTS = 4096;

    /** Diagnostic shader overrides disable the fast entity path so diagnostic colors match vanilla. */
    private static final boolean DIAG_OVERRIDE = detectDiagEnv();

    /** Render-thread nesting depth for {@code GameRenderer.renderItemInHand} (uses hudProjection, not world camera). */
    private static int handPassDepth = 0;

    private GpuEntityConfig() {}

    public static void enterHandPass() {
        handPassDepth++;
    }

    public static void exitHandPass() {
        if (handPassDepth > 0) {
            handPassDepth--;
        }
    }

    public static boolean isInHandPass() {
        return handPassDepth > 0;
    }

    public static boolean shouldUseGpuEntities() {
        if (!ENABLED || DIAG_OVERRIDE) {
            return false;
        }
        try {
            return !ShaderPackManager.getInstance().isEnabled();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean detectDiagEnv() {
        for (Map.Entry<String, String> entry : System.getenv().entrySet()) {
            String key = entry.getKey();
            if (key != null && key.startsWith("DX12_DIAG_") && "1".equals(entry.getValue())) {
                return true;
            }
        }
        return false;
    }
}
