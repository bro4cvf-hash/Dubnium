package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12ShaderCompiler;
import com.xgdt.dx12.shaderpack.ShaderPackManager;

/**
 * Runtime configuration and gating flags for the GPU-driven D3D12 terrain engine.
 *
 * <p>System properties:
 * <ul>
 *   <li>{@code -Ddx12.gpuTerrain} (default {@code true})</li>
 *   <li>{@code -Ddx12.gpuWater} (default {@code true})</li>
 *   <li>{@code -Ddx12.gpuTerrain20B} (default {@code false})</li>
 *   <li>{@code -Ddx12.gpuTerrainHiZ} (default {@code true})</li>
 *   <li>{@code -Ddx12.gpuTerrainBucketCull} (default {@code true})</li>
 *   <li>{@code -Ddx12.gpuTerrainGraphCull} (default {@code true})</li>
 *   <li>{@code -Ddx12.gpuTerrainMatDowngrade} (default {@code true})</li>
 *   <li>{@code -Ddx12.gpuTerrainSkipVanillaReupload} (default {@code true})</li>
 *   <li>{@code -Ddx12.directMesher} (default {@code true})</li>
 *   <li>{@code -Ddx12.gpuTerrainMaxSections} (default {@code 16384})</li>
 *   <li>{@code -Ddx12.gpuTerrainArenaVerts} (default {@code 8388608} = 128 MB at 16B/vert)</li>
 * </ul>
 */
public final class GpuTerrainConfig {
    private static final boolean ENABLED = getBoolProp("dx12.gpuTerrain", true);
    private static final boolean IRIS_SHADOWS_ENABLED = getBoolProp("dx12.irisShadows", true);
    private static final boolean WATER_ENABLED = getBoolProp("dx12.gpuWater", true);
    private static final boolean USE_20_BYTE_VERTS = getBoolProp("dx12.gpuTerrain20B", false);
    private static final boolean HIZ_ENABLED = getBoolProp("dx12.gpuTerrainHiZ", true);
    private static final boolean BUCKET_CULL_ENABLED = getBoolProp("dx12.gpuTerrainBucketCull", true);
    private static final boolean GRAPH_CULL_ENABLED = getBoolProp("dx12.gpuTerrainGraphCull", true);
    private static final boolean FOG_CULL = getBoolProp("dx12.gpuTerrainFogCull", true);
    private static final boolean MAT_DOWNGRADE_ENABLED = getBoolProp("dx12.gpuTerrainMatDowngrade", true);
    private static final boolean SKIP_VANILLA_REUPLOAD = getBoolProp("dx12.gpuTerrainSkipVanillaReupload", true);
    private static final boolean DIRECT_MESHER_ENABLED = getBoolProp("dx12.directMesher", true);
    private static final int MAX_SECTIONS = Math.max(64, getIntProp("dx12.gpuTerrainMaxSections", 16384));
    private static final int ARENA_VERTS = Math.max(65536, getIntProp("dx12.gpuTerrainArenaVerts", 8388608));
    private static final boolean HAS_DIAG_ENV = Dx12ShaderCompiler.hasAnyDiagOverride();

    private GpuTerrainConfig() {}

    public static boolean isEnabled() {
        return ENABLED;
    }

    public static boolean isWaterEnabled() {
        return WATER_ENABLED;
    }

    public static boolean use20ByteVerts() {
        return USE_20_BYTE_VERTS;
    }

    public static boolean isHiZEnabled() {
        return HIZ_ENABLED;
    }

    public static boolean isBucketCullEnabled() {
        return BUCKET_CULL_ENABLED;
    }

    public static boolean isGraphCullEnabled() {
        return GRAPH_CULL_ENABLED;
    }

    public static boolean isFogCullEnabled() {
        return FOG_CULL;
    }

    public static boolean shouldUseFogCull() {
        return FOG_CULL && shouldUseGpuTerrain() && GpuTerrainFogState.isFogCullAllowed();
    }

    public static boolean isMaterialDowngradeEnabled() {
        return MAT_DOWNGRADE_ENABLED;
    }

    /**
     * Returns {@code true} when already-resident GPU terrain sections should skip
     * duplicate vanilla {@code UberGpuBuffer} re-uploads on dirty rebuilds.
     */
    public static boolean shouldSkipVanillaReupload() {
        return shouldUseGpuTerrain() && SKIP_VANILLA_REUPLOAD;
    }

    /**
     * Returns {@code true} when the 1-pass {@link DirectTerrainMesher} should bypass
     * vanilla {@code BufferBuilder}/{@code MeshData} during section compilation.
     */
    public static boolean shouldUseDirectMesher() {
        return shouldUseGpuTerrain() && DIRECT_MESHER_ENABLED;
    }

    public static int getMaxSections() {
        return MAX_SECTIONS;
    }

    public static int getArenaVertexCapacity() {
        return ARENA_VERTS;
    }

    public static boolean hasDiagEnvOverride() {
        return HAS_DIAG_ENV;
    }

    /**
     * Returns {@code true} only when GPU-driven terrain is enabled, no HLSL
     * shader pack is active, and no {@code DX12_DIAG_*} env var is set to {@code "1"}.
     */
    public static boolean shouldUseGpuTerrain() {
        if (!ENABLED || HAS_DIAG_ENV) {
            return false;
        }
        try {
            return ShaderPackManager.getInstance().allowsRasterGpuEngines();
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Returns {@code true} when GPU terrain geometry should stay resident in VRAM —
     * either for the main GPU terrain pass or to feed native Iris {@code shadowtex0}.
     */
    public static boolean shouldUploadGpuTerrain() {
        if (shouldUseGpuTerrain()) {
            return true;
        }
        if (!ENABLED || !IRIS_SHADOWS_ENABLED) {
            return false;
        }
        try {
            ShaderPackManager spm = ShaderPackManager.getInstance();
            return spm.isEnabled() && spm.hasActiveIrisGbuffers() && !spm.hasRaytracePass();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns {@code true} only when both GPU-driven terrain and GPU water/translucent
     * rendering are enabled.
     */
    public static boolean shouldUseGpuWater() {
        return shouldUseGpuTerrain() && WATER_ENABLED;
    }

    private static boolean getBoolProp(String name, boolean defaultValue) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    private static int getIntProp(String name, int defaultValue) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }
}
