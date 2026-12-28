package com.xgdt.dx12.entity;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.dx12.Dx12ShaderCompiler;
import com.xgdt.dx12.shaderpack.ShaderPackManager;

/**
 * Runtime configuration and gating for the GPU-driven instanced entity renderer.
 */
public final class GpuEntityConfig {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.gpuEntities", "true"));
    public static final boolean ENTITY_CUTOUT_CULL_FIX =
        Boolean.parseBoolean(System.getProperty("dx12.entityCutoutCullFix", "true"));
    public static final boolean GPU_ENTITIES_WITH_RASTER_SHADERPACKS =
        Boolean.parseBoolean(System.getProperty("dx12.gpuEntitiesWithRasterShaderpacks", "true"));
    public static final int MAX_ARENA_VERTICES =
        Math.max(4096, Integer.getInteger("dx12.gpuEntitiesMaxVerts", 1048576));
    public static final int MAX_ARENA_INDICES =
        Math.max(8192, Integer.getInteger("dx12.gpuEntitiesMaxIndices", 2097152));
    public static final int MAX_INSTANCES =
        Math.max(256, Integer.getInteger("dx12.gpuEntitiesMaxInstances", 131072));
    public static final int MAX_SHADOWS =
        Math.max(64, Integer.getInteger("dx12.gpuEntitiesMaxShadows", 8192));

    /** Max bindless skin descriptor slots managed by native renderer. */
    public static final int MAX_SKIN_SLOTS = 4096;

    /** Diagnostic shader overrides disable the fast entity path so diagnostic colors match vanilla. */
    private static final boolean DIAG_OVERRIDE = Dx12ShaderCompiler.hasAnyDiagOverride();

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

    /**
     * Returns {@code true} when rendering to an offscreen target (e.g. {@code GuiItemAtlas}
     * hotbar/inventory items or {@code PictureInPictureRenderer}) or in an orthographic pass.
     */
    public static boolean isOffscreenOrGuiPass() {
        return RenderSystem.outputColorTextureOverride != null
            || RenderSystem.outputDepthTextureOverride != null
            || RenderSystem.getProjectionType() == ProjectionType.ORTHOGRAPHIC;
    }

    public static boolean shouldUseGpuEntities() {
        if (!ENABLED || DIAG_OVERRIDE) {
            return false;
        }
        try {
            ShaderPackManager mgr = ShaderPackManager.getInstance();
            if (!mgr.isEnabled()) {
                return true;
            }
            return GPU_ENTITIES_WITH_RASTER_SHADERPACKS && !mgr.hasRaytracePass();
        } catch (Throwable ignored) {
            return true;
        }
    }
}
