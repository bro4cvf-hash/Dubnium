package com.xgdt.dx12.entity.mixinhelp;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.entity.GpuEntityManager;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.resources.Identifier;

/**
 * Classifies and caches {@link RenderType} eligibility flags and {@code Sampler0} texture location
 * for GPU-driven entity model capture.
 */
public final class RenderTypeMetaCache {

    private static final String SAMPLER0 = "Sampler0";
    private static final int RT_CACHE_MAX = 1024;

    public static final class CachedMeta {
        public final int flags;
        public final Identifier sampler0;

        CachedMeta(int flags, Identifier sampler0) {
            this.flags = flags;
            this.sampler0 = sampler0;
        }
    }

    private static final CachedMeta INELIGIBLE_META = new CachedMeta(-1, null);
    private static final IdentityHashMap<RenderType, CachedMeta> RT_META_CACHE = new IdentityHashMap<>(64);

    public static final int SKIP_PIPELINE_UNSUPPORTED = 0;
    public static final int SKIP_GLINT_TRANSFORM = 1;
    public static final int SKIP_OUTPUT_TARGET = 2;
    public static final int SKIP_TEX_OR_LAYER_TRANSFORM = 3;
    public static final int SKIP_MISSING_LM_OR_OV = 4;
    public static final int SKIP_MISSING_SAMPLER0 = 5;
    public static final int SKIP_OTHER = 6;
    private static final String[] SKIP_NAMES = {
        "pipelineUnsupported", "glintTransform", "outputTarget",
        "texOrLayerTransform", "missingLmOrOv", "missingSampler0", "other"
    };
    private static final int[] SKIP_COUNTS = new int[SKIP_NAMES.length];
    private static final int MAX_SKIP_PIPELINES = 64;
    private static final HashMap<String, Integer> SKIP_PIPELINES = new HashMap<>(16);

    public static final boolean HANDLES_READY;
    private static final VarHandle RT_STATE;
    private static final VarHandle RS_PIPELINE;
    private static final VarHandle RS_TEXTURES;
    private static final VarHandle RS_TEX_TRANSFORM;
    private static final VarHandle RS_LAYERING;
    private static final VarHandle RS_USE_LIGHTMAP;
    private static final VarHandle RS_USE_OVERLAY;
    private static final VarHandle TB_LOCATION;

    static {
        VarHandle rtState = null;
        VarHandle rsPipeline = null;
        VarHandle rsTextures = null;
        VarHandle rsTexTransform = null;
        VarHandle rsLayering = null;
        VarHandle rsUseLightmap = null;
        VarHandle rsUseOverlay = null;
        VarHandle tbLocation = null;
        boolean ready = false;
        try {
            MethodHandles.Lookup rtLookup =
                MethodHandles.privateLookupIn(RenderType.class, MethodHandles.lookup());
            rtState = rtLookup.findVarHandle(RenderType.class, "state", RenderSetup.class);

            MethodHandles.Lookup rsLookup =
                MethodHandles.privateLookupIn(RenderSetup.class, MethodHandles.lookup());
            rsPipeline = rsLookup.findVarHandle(RenderSetup.class, "pipeline", RenderPipeline.class);
            rsTextures = rsLookup.findVarHandle(RenderSetup.class, "textures", Map.class);
            rsTexTransform = rsLookup.findVarHandle(RenderSetup.class, "textureTransform", TextureTransform.class);
            rsLayering = rsLookup.findVarHandle(RenderSetup.class, "layeringTransform", LayeringTransform.class);
            rsUseLightmap = rsLookup.findVarHandle(RenderSetup.class, "useLightmap", boolean.class);
            rsUseOverlay = rsLookup.findVarHandle(RenderSetup.class, "useOverlay", boolean.class);

            Class<?> tbClass = Class.forName(
                "net.minecraft.client.renderer.rendertype.RenderSetup$TextureBinding"
            );
            MethodHandles.Lookup tbLookup =
                MethodHandles.privateLookupIn(tbClass, MethodHandles.lookup());
            tbLocation = tbLookup.findVarHandle(tbClass, "location", Identifier.class);
            ready = true;
        } catch (Throwable t) {
            System.err.println("[dx12-gpu-entity] Failed to resolve RenderSetup VarHandles: " + t);
        }
        RT_STATE = rtState;
        RS_PIPELINE = rsPipeline;
        RS_TEXTURES = rsTextures;
        RS_TEX_TRANSFORM = rsTexTransform;
        RS_LAYERING = rsLayering;
        RS_USE_LIGHTMAP = rsUseLightmap;
        RS_USE_OVERLAY = rsUseOverlay;
        TB_LOCATION = tbLocation;
        HANDLES_READY = ready;
    }

    public static CachedMeta getOrCacheMeta(RenderType renderType) {
        if (renderType == null) {
            return INELIGIBLE_META;
        }
        CachedMeta cached = RT_META_CACHE.get(renderType);
        if (cached != null) {
            return cached;
        }
        CachedMeta computed = computeMeta(renderType);
        if (RT_META_CACHE.size() >= RT_CACHE_MAX) {
            RT_META_CACHE.clear();
        }
        RT_META_CACHE.put(renderType, computed);
        return computed;
    }

    @SuppressWarnings("unchecked")
    private static CachedMeta computeMeta(RenderType renderType) {
        RenderSetup setup = (RenderSetup) RT_STATE.get(renderType);
        if (setup == null) {
            return skip(SKIP_OTHER);
        }
        // Fast-reject unsupported pipelines (decals, shadows, etc.) by identity
        // before reading remaining RenderSetup fields.
        int flags;
        boolean isEmissive = false;
        boolean isGlint = false;
        boolean isOutline = false;
        RenderPipeline pipeline = (RenderPipeline) RS_PIPELINE.get(setup);
        if (pipeline == RenderPipelines.ENTITY_SOLID) {
            flags = 0;
        } else if (pipeline == RenderPipelines.ENTITY_CUTOUT_CULL) {
            flags = GpuEntityManager.FLAG_CUTOUT_DISCARD;
        } else if (pipeline == RenderPipelines.ENTITY_CUTOUT
                || pipeline == RenderPipelines.ARMOR_CUTOUT_NO_CULL) {
            flags = GpuEntityManager.FLAG_CUTOUT_DISCARD | GpuEntityManager.FLAG_NO_BACKFACE_CULL;
        } else if (pipeline == RenderPipelines.ENTITY_TRANSLUCENT
                || pipeline == RenderPipelines.ENTITY_TRANSLUCENT_CULL) {
            // Route sortOnUpload entity overlays (e.g. HorseMarkingLayer, WolfCollarLayer) through
            // GpuEntityManager too; splitting base and overlay across GPU/vanilla paths causes
            // non-identical matrix math and coplanar diagonal Z-fighting.
            // GpuEntityManager.sortTranslucentBackToFront() handles stable back-to-front ordering.
            // MC 26.2 ENTITY_TRANSLUCENT / ENTITY_TRANSLUCENT_CULL define ALPHA_CUTOUT = 0.1f and write depth.
            // Without FLAG_CUTOUT_DISCARD, transparent outer-sleeve/overlay pixels (a == 0) would write depth.
            flags = GpuEntityManager.FLAG_CUTOUT_DISCARD | GpuEntityManager.FLAG_TRANSLUCENT;
            if (!pipeline.isCull()) {
                flags |= GpuEntityManager.FLAG_NO_BACKFACE_CULL;
            }
        } else if (pipeline == RenderPipelines.EYES
                || pipeline == RenderPipelines.ENTITY_TRANSLUCENT_EMISSIVE
                || isEmissivePipeline(pipeline)) {
            isEmissive = true;
            flags = GpuEntityManager.FLAG_EMISSIVE
                | GpuEntityManager.FLAG_CUTOUT_DISCARD
                | GpuEntityManager.FLAG_TRANSLUCENT;
            if (!pipeline.isCull()) {
                flags |= GpuEntityManager.FLAG_NO_BACKFACE_CULL;
            }
        } else if (pipeline == RenderPipelines.GLINT) {
            TextureTransform tt = (TextureTransform) RS_TEX_TRANSFORM.get(setup);
            LayeringTransform lt = (LayeringTransform) RS_LAYERING.get(setup);
            if (tt == TextureTransform.ARMOR_ENTITY_GLINT_TEXTURING
                    && (lt == LayeringTransform.VIEW_OFFSET_Z_LAYERING || lt == LayeringTransform.NO_LAYERING)) {
                isGlint = true;
                flags = GpuEntityManager.FLAG_GLINT
                    | GpuEntityManager.FLAG_ARMOR_GLINT
                    | GpuEntityManager.FLAG_NO_BACKFACE_CULL;
            } else if (tt == TextureTransform.ENTITY_GLINT_TEXTURING
                    && lt == LayeringTransform.NO_LAYERING) {
                isGlint = true;
                flags = GpuEntityManager.FLAG_GLINT | GpuEntityManager.FLAG_NO_BACKFACE_CULL;
            } else {
                return skip(SKIP_GLINT_TRANSFORM);
            }
        } else if (pipeline == RenderPipelines.OUTLINE_NO_CULL) {
            isOutline = true;
            flags = GpuEntityManager.FLAG_OUTLINE | GpuEntityManager.FLAG_NO_BACKFACE_CULL;
        } else {
            // MC 26.3 ENTITY_SOLID_Z_OFFSET_FORWARD, ENTITY_CUTOUT_Z_OFFSET, and ARMOR_DECAL_CUTOUT_NO_CULL
            // stay on vanilla fallback until dedicated bias/EQUAL-depth-no-blend PSOs are added.
            return skipPipeline(pipeline);
        }

        if (!isGlint) {
            if ((TextureTransform) RS_TEX_TRANSFORM.get(setup) != TextureTransform.DEFAULT_TEXTURING) {
                return skip(SKIP_TEX_OR_LAYER_TRANSFORM);
            }
            if ((LayeringTransform) RS_LAYERING.get(setup) != LayeringTransform.NO_LAYERING) {
                return skip(SKIP_TEX_OR_LAYER_TRANSFORM);
            }
        }
        if (!isEmissive && !isGlint && !isOutline
                && (!((boolean) RS_USE_LIGHTMAP.get(setup))
                        || !((boolean) RS_USE_OVERLAY.get(setup)))) {
            return skip(SKIP_MISSING_LM_OR_OV);
        }

        Map<String, Object> textures = (Map<String, Object>) RS_TEXTURES.get(setup);
        if (textures == null || textures.isEmpty()) {
            return skip(SKIP_MISSING_SAMPLER0);
        }
        Object binding = textures.get(SAMPLER0);
        if (binding == null) {
            return skip(SKIP_MISSING_SAMPLER0);
        }
        Identifier location = (Identifier) TB_LOCATION.get(binding);
        if (location == null) {
            return skip(SKIP_MISSING_SAMPLER0);
        }
        return new CachedMeta(flags, location);
    }

    private static boolean isEmissivePipeline(RenderPipeline pipeline) {
        if (pipeline == null || pipeline.getLocation() == null) {
            return false;
        }
        String path = pipeline.getLocation().getPath();
        return path != null && (path.contains("eyes") || path.contains("emissive"));
    }

    private static CachedMeta skip(int reason) {
        if (Dx12RenderProf.ENABLED) {
            SKIP_COUNTS[reason]++;
        }
        return INELIGIBLE_META;
    }

    private static CachedMeta skipPipeline(RenderPipeline pipeline) {
        if (Dx12RenderProf.ENABLED) {
            SKIP_COUNTS[SKIP_PIPELINE_UNSUPPORTED]++;
            String name = (pipeline != null && pipeline.getLocation() != null)
                ? pipeline.getLocation().toString()
                : "null";
            Integer prev = SKIP_PIPELINES.get(name);
            if (prev != null) {
                SKIP_PIPELINES.put(name, prev + 1);
            } else if (SKIP_PIPELINES.size() < MAX_SKIP_PIPELINES) {
                SKIP_PIPELINES.put(name, 1);
            }
        }
        return INELIGIBLE_META;
    }

    /** Formats and resets per-reason {@link RenderType} cache skip counters (populated when profiling is enabled). */
    public static String formatAndResetSkipStats() {
        StringBuilder sb = new StringBuilder(160);
        for (int i = 0; i < SKIP_NAMES.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(SKIP_NAMES[i]).append('=').append(SKIP_COUNTS[i]);
            SKIP_COUNTS[i] = 0;
        }
        if (!SKIP_PIPELINES.isEmpty()) {
            sb.append(" | pipelines={");
            boolean first = true;
            for (Map.Entry<String, Integer> e : SKIP_PIPELINES.entrySet()) {
                if (!first) sb.append(", ");
                first = false;
                sb.append(e.getKey()).append(':').append(e.getValue());
            }
            sb.append('}');
            SKIP_PIPELINES.clear();
        }
        return sb.toString();
    }

    private RenderTypeMetaCache() {
    }
}
