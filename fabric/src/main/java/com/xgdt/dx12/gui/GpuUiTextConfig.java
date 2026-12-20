package com.xgdt.dx12.gui;

import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.Map;

/**
 * Runtime configuration and gating for the GPU-driven world text and 2D HUD quad renderer.
 */
public final class GpuUiTextConfig {
    public static final boolean WORLD_TEXT_ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuWorldText", "true"));
    public static final boolean HUD_ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuHud", "true"));
    public static final boolean HUD_TEXT_ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuHudText", "true"));
    public static final int MAX_GLYPHS =
        Math.max(1024, Integer.getInteger("dx12.gpuMaxGlyphs", 65536));
    public static final int MAX_UI_QUADS =
        Math.max(1024, Integer.getInteger("dx12.gpuMaxUiQuads", 32768));

    private static final boolean HAS_DIAG_OVERRIDE = detectDiagOverride();

    private GpuUiTextConfig() {}

    public static boolean shouldUseGpuWorldText() {
        return WORLD_TEXT_ENABLED && isRuntimeAllowed();
    }

    public static boolean shouldUseGpuHud() {
        return HUD_ENABLED && isRuntimeAllowed();
    }

    public static boolean shouldUseGpuHudText() {
        return HUD_ENABLED && HUD_TEXT_ENABLED && isRuntimeAllowed();
    }

    public static boolean shouldUseAny() {
        return (WORLD_TEXT_ENABLED || HUD_ENABLED) && isRuntimeAllowed();
    }

    private static boolean isRuntimeAllowed() {
        if (HAS_DIAG_OVERRIDE) {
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
