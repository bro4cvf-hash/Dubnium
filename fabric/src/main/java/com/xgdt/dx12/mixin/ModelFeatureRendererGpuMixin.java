package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.entity.GpuEntityConfig;
import com.xgdt.dx12.entity.GpuEntityManager;
import com.xgdt.dx12.entity.StaticBlockEntityCache;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.client.renderer.rendertype.OutputTarget;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks MC 26.2 {@link ModelFeatureRenderer} to route eligible entity models
 * (players, mobs, animals, villagers, bosses, armor stands, boats, minecarts, armor, capes)
 * into {@link GpuEntityManager} for zero-allocation GPU-driven instanced rendering.
 *
 * <p>Unsupported render types (breaking decals, custom texture/layering transforms,
 * non-main targets) fall back seamlessly to vanilla {@code prepareModel}. Enchanted armor
 * ({@code ARMOR_ENTITY_GLINT}) and entity glint ({@code ENTITY_GLINT}) are captured into
 * {@link GpuEntityManager#PASS_GLINT} so they share identical clip-space depth with their
 * base armor/entity geometry. Sprite-backed models
 * (chests, double chests, ender chests, shulker boxes, beds, banners, armor trims),
 * translucent entity overlays (horse markings, collars, emissive eye layers), and emissive
 * layers are captured via {@link GpuEntityManager} so coplanar overlays share identical
 * clip-space depth with their base model.
 *
 * <p>Note: {@code executeGroup} and {@code finishExecute} are declared on superclass
 * {@code RenderTypeFeatureRenderer}, not {@link ModelFeatureRenderer}. Flush/reset
 * dispatch must be hooked on {@code RenderTypeFeatureRenderer} (or
 * {@code FeatureRenderDispatcher}) rather than injected here.
 */
@Mixin(ModelFeatureRenderer.class)
public abstract class ModelFeatureRendererGpuMixin {

    @Unique
    private static final String DX12_SAMPLER0 = "Sampler0";

    @Unique
    private static final VarHandle DX12_RT_STATE;
    @Unique
    private static final VarHandle DX12_RS_PIPELINE;
    @Unique
    private static final VarHandle DX12_RS_TEXTURES;
    @Unique
    private static final VarHandle DX12_RS_TEX_TRANSFORM;
    @Unique
    private static final VarHandle DX12_RS_OUTPUT_TARGET;
    @Unique
    private static final VarHandle DX12_RS_LAYERING;
    @Unique
    private static final VarHandle DX12_RS_USE_LIGHTMAP;
    @Unique
    private static final VarHandle DX12_RS_USE_OVERLAY;
    @Unique
    private static final VarHandle DX12_TB_LOCATION;
    @Unique
    private static final boolean DX12_HANDLES_READY;

    static {
        VarHandle rtState = null;
        VarHandle rsPipeline = null;
        VarHandle rsTextures = null;
        VarHandle rsTexTransform = null;
        VarHandle rsOutputTarget = null;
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
            rsOutputTarget = rsLookup.findVarHandle(RenderSetup.class, "outputTarget", OutputTarget.class);
            rsLayering = rsLookup.findVarHandle(RenderSetup.class, "layeringTransform", LayeringTransform.class);
            rsUseLightmap = rsLookup.findVarHandle(RenderSetup.class, "useLightmap", boolean.class);
            rsUseOverlay = rsLookup.findVarHandle(RenderSetup.class, "useOverlay", boolean.class);

            Class<?> tbClass = Class.forName(
                "net.minecraft.client.renderer.rendertype.RenderSetup$TextureBinding");
            MethodHandles.Lookup tbLookup =
                MethodHandles.privateLookupIn(tbClass, MethodHandles.lookup());
            tbLocation = tbLookup.findVarHandle(tbClass, "location", Identifier.class);
            ready = true;
        } catch (Throwable t) {
            System.err.println("[dx12-gpu-entity] Failed to resolve RenderSetup VarHandles: " + t);
        }
        DX12_RT_STATE = rtState;
        DX12_RS_PIPELINE = rsPipeline;
        DX12_RS_TEXTURES = rsTextures;
        DX12_RS_TEX_TRANSFORM = rsTexTransform;
        DX12_RS_OUTPUT_TARGET = rsOutputTarget;
        DX12_RS_LAYERING = rsLayering;
        DX12_RS_USE_LIGHTMAP = rsUseLightmap;
        DX12_RS_USE_OVERLAY = rsUseOverlay;
        DX12_TB_LOCATION = tbLocation;
        DX12_HANDLES_READY = ready;
    }

    @Unique
    private static final int DX12_RT_CACHE_MAX = 1024;

    @Unique
    private static final class CachedMeta {
        final int flags;
        final Identifier sampler0;

        CachedMeta(int flags, Identifier sampler0) {
            this.flags = flags;
            this.sampler0 = sampler0;
        }
    }

    @Unique
    private static final CachedMeta DX12_INELIGIBLE_META = new CachedMeta(-1, null);

    @Unique
    private static final IdentityHashMap<RenderType, CachedMeta> DX12_RT_META_CACHE =
        new IdentityHashMap<>(64);

    @Unique
    private TextureManager dx12_textureManager;

    @Unique
    private boolean dx12_setupAnimDone;

    @Unique
    private boolean dx12_groupCaptureEnabled;

    @Unique
    private GpuEntityManager dx12_entityMgr;

    @Inject(method = "buildGroup", at = @At("HEAD"), remap = false)
    private void dx12_captureFrameContext(
            FeatureFrameContext context,
            List<ModelFeatureRenderer.Submit<?>> submits,
            CallbackInfo ci) {
        TextureManager texMgr = (context != null) ? context.textureManager() : null;
        this.dx12_textureManager = texMgr;
        this.dx12_setupAnimDone = false;
        if (DX12_HANDLES_READY
                && texMgr != null
                && !GpuEntityConfig.isInHandPass()
                && GpuEntityConfig.shouldUseGpuEntities()) {
            GpuEntityManager mgr = GpuEntityManager.getInstance();
            if (mgr.isInFrame() && Dx12Device.sharedEncoder() != null && mgr.ensureInitialized()) {
                this.dx12_entityMgr = mgr;
                this.dx12_groupCaptureEnabled = true;
            } else {
                this.dx12_entityMgr = null;
                this.dx12_groupCaptureEnabled = false;
            }
        } else {
            this.dx12_entityMgr = null;
            this.dx12_groupCaptureEnabled = false;
        }
    }

    @Inject(method = "buildGroup", at = @At("RETURN"), remap = false)
    private void dx12_releaseFrameContext(
            FeatureFrameContext context,
            List<ModelFeatureRenderer.Submit<?>> submits,
            CallbackInfo ci) {
        this.dx12_textureManager = null;
        this.dx12_entityMgr = null;
        this.dx12_groupCaptureEnabled = false;
        this.dx12_setupAnimDone = false;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Inject(method = "prepareModel", at = @At("HEAD"), cancellable = true, remap = false)
    private <S> void dx12_tryCaptureModel(ModelFeatureRenderer.Submit<S> submit, CallbackInfo ci) {
        this.dx12_setupAnimDone = false;
        TextureAtlasSprite sprite = submit.sprite();
        boolean hasSprite = sprite != null;
        if (!this.dx12_groupCaptureEnabled) {
            if (hasSprite && Dx12RenderProf.ENABLED) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 0, 1, 0);
            }
            return;
        }
        // Breaking decals use pose-projected UVs (SheetedDecalTextureGenerator); keep vanilla fallback
        // so cracks never render at wrong UVs.
        if (submit.sheetedDecalPose() != null) {
            if (hasSprite && Dx12RenderProf.ENABLED) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 0, 1, 0);
            }
            return;
        }
        TextureManager texMgr = this.dx12_textureManager;
        GpuEntityManager mgr = this.dx12_entityMgr;

        RenderType renderType = submit.renderType();
        CachedMeta meta = dx12_getOrCacheMeta(renderType);
        if (meta.flags < 0 || (!hasSprite && meta.sampler0 == null)) {
            if (hasSprite && Dx12RenderProf.ENABLED) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 0, 1, 0);
            }
            return;
        }

        AbstractTexture texture = null;
        if (hasSprite) {
            Identifier atlasLoc = sprite.atlasLocation();
            if (atlasLoc != null) {
                texture = texMgr.getTexture(atlasLoc);
            }
            if (texture == null && meta.sampler0 != null) {
                texture = texMgr.getTexture(meta.sampler0);
            }
        } else {
            texture = texMgr.getTexture(meta.sampler0);
        }
        if (texture == null) {
            if (hasSprite && Dx12RenderProf.ENABLED) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 0, 1, 0);
            }
            return;
        }
        GpuTextureView view = texture.getTextureView();
        if (!(view instanceof Dx12GpuTextureView dx12View)) {
            if (hasSprite && Dx12RenderProf.ENABLED) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 0, 1, 0);
            }
            return;
        }
        long texViewHandle = dx12View.handle();
        if (texViewHandle == 0L) {
            if (hasSprite && Dx12RenderProf.ENABLED) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 0, 1, 0);
            }
            return;
        }

        Model model = submit.model();
        if (!mgr.isModelEligible(model)) {
            if (hasSprite && Dx12RenderProf.ENABLED) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 0, 1, 0);
            }
            return;
        }
        S state = submit.state();
        // Run vanilla animation setup once so all poses/limbs/capes/wings match 1:1.
        model.setupAnim(state);

        StaticBlockEntityCache staticBeCache = StaticBlockEntityCache.getInstance();
        boolean capturingStaticBe = staticBeCache.beginModelCapture(submit.pose().pose());
        boolean captured = false;
        try {
            if (hasSprite) {
                captured = mgr.tryCaptureModel(
                        model,
                        state,
                        submit.pose().pose(),
                        texViewHandle,
                        submit.lightCoords(),
                        submit.overlayCoords(),
                        submit.tintedColor(),
                        meta.flags | GpuEntityManager.FLAG_SPRITE_UV,
                        sprite.getU0(),
                        sprite.getV0(),
                        sprite.getU1(),
                        sprite.getV1());
            } else {
                captured = mgr.tryCaptureModel(
                        model,
                        state,
                        submit.pose().pose(),
                        texViewHandle,
                        submit.lightCoords(),
                        submit.overlayCoords(),
                        submit.tintedColor(),
                        meta.flags);
            }
        } finally {
            if (capturingStaticBe) {
                staticBeCache.finishModelCapture(captured);
            }
        }
        if (captured) {
            if (hasSprite && Dx12RenderProf.ENABLED) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 1, 0, 0);
            }
            ci.cancel();
            return;
        }
        if (hasSprite && Dx12RenderProf.ENABLED) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 0, 1, 0);
        }
        // Fallback to vanilla prepareModel without calling model.setupAnim(state) a second time.
        this.dx12_setupAnimDone = true;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Redirect(
        method = "prepareModel",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/model/Model;setupAnim(Ljava/lang/Object;)V"),
        remap = false
    )
    private void dx12_skipDuplicateSetupAnim(Model model, Object state) {
        if (this.dx12_setupAnimDone) {
            this.dx12_setupAnimDone = false;
            return;
        }
        model.setupAnim(state);
    }

    @Unique
    private static CachedMeta dx12_getOrCacheMeta(RenderType renderType) {
        if (renderType == null) {
            return DX12_INELIGIBLE_META;
        }
        CachedMeta cached = DX12_RT_META_CACHE.get(renderType);
        if (cached != null) {
            return cached;
        }
        CachedMeta computed = dx12_computeMeta(renderType);
        if (DX12_RT_META_CACHE.size() >= DX12_RT_CACHE_MAX) {
            DX12_RT_META_CACHE.clear();
        }
        DX12_RT_META_CACHE.put(renderType, computed);
        return computed;
    }

    @SuppressWarnings("unchecked")
    @Unique
    private static CachedMeta dx12_computeMeta(RenderType renderType) {
        RenderSetup setup = (RenderSetup) DX12_RT_STATE.get(renderType);
        if (setup == null) {
            return DX12_INELIGIBLE_META;
        }
        // Fast-reject unsupported pipelines (decals, shadows, etc.) by identity
        // before reading remaining RenderSetup fields.
        int flags;
        boolean isEmissive = false;
        boolean isGlint = false;
        RenderPipeline pipeline = (RenderPipeline) DX12_RS_PIPELINE.get(setup);
        if (pipeline == RenderPipelines.ENTITY_SOLID) {
            flags = 0;
        } else if (pipeline == RenderPipelines.ENTITY_CUTOUT_CULL) {
            flags = GpuEntityManager.FLAG_CUTOUT_DISCARD;
        } else if (pipeline == RenderPipelines.ENTITY_CUTOUT
                || pipeline == RenderPipelines.ARMOR_CUTOUT_NO_CULL) {
            flags = GpuEntityManager.FLAG_CUTOUT_DISCARD | GpuEntityManager.FLAG_NO_BACKFACE_CULL;
        } else if (pipeline == RenderPipelines.ENTITY_TRANSLUCENT
                || pipeline == RenderPipelines.ARMOR_TRANSLUCENT
                || pipeline == RenderPipelines.ENTITY_TRANSLUCENT_CULL) {
            // Route sortOnUpload entity overlays (e.g. HorseMarkingLayer, WolfCollarLayer) through
            // GpuEntityManager too; splitting base and overlay across GPU/vanilla paths causes
            // non-identical matrix math and coplanar diagonal Z-fighting.
            // GpuEntityManager.sortTranslucentBackToFront() handles stable back-to-front ordering.
            flags = GpuEntityManager.FLAG_TRANSLUCENT;
            if (!pipeline.isCull()) {
                flags |= GpuEntityManager.FLAG_NO_BACKFACE_CULL;
            }
        } else if (pipeline == RenderPipelines.EYES
                || pipeline == RenderPipelines.ENTITY_TRANSLUCENT_EMISSIVE
                || dx12_isEmissivePipeline(pipeline)) {
            isEmissive = true;
            flags = GpuEntityManager.FLAG_EMISSIVE | GpuEntityManager.FLAG_TRANSLUCENT;
            if (!pipeline.isCull()) {
                flags |= GpuEntityManager.FLAG_NO_BACKFACE_CULL;
            }
        } else if (pipeline == RenderPipelines.GLINT) {
            TextureTransform tt = (TextureTransform) DX12_RS_TEX_TRANSFORM.get(setup);
            LayeringTransform lt = (LayeringTransform) DX12_RS_LAYERING.get(setup);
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
                return DX12_INELIGIBLE_META;
            }
        } else {
            return DX12_INELIGIBLE_META;
        }

        if ((OutputTarget) DX12_RS_OUTPUT_TARGET.get(setup) != OutputTarget.MAIN_TARGET) {
            return DX12_INELIGIBLE_META;
        }
        if (!isGlint) {
            if ((TextureTransform) DX12_RS_TEX_TRANSFORM.get(setup) != TextureTransform.DEFAULT_TEXTURING) {
                return DX12_INELIGIBLE_META;
            }
            if ((LayeringTransform) DX12_RS_LAYERING.get(setup) != LayeringTransform.NO_LAYERING) {
                return DX12_INELIGIBLE_META;
            }
        }

        if (!isEmissive && !isGlint
                && (!((boolean) DX12_RS_USE_LIGHTMAP.get(setup))
                        || !((boolean) DX12_RS_USE_OVERLAY.get(setup)))) {
            return DX12_INELIGIBLE_META;
        }

        Map<String, Object> textures = (Map<String, Object>) DX12_RS_TEXTURES.get(setup);
        if (textures == null || textures.isEmpty()) {
            return DX12_INELIGIBLE_META;
        }
        Object binding = textures.get(DX12_SAMPLER0);
        if (binding == null) {
            return DX12_INELIGIBLE_META;
        }
        Identifier location = (Identifier) DX12_TB_LOCATION.get(binding);
        if (location == null) {
            return DX12_INELIGIBLE_META;
        }
        return new CachedMeta(flags, location);
    }

    @Unique
    private static boolean dx12_isEmissivePipeline(RenderPipeline pipeline) {
        if (pipeline == null || pipeline.getLocation() == null) {
            return false;
        }
        String path = pipeline.getLocation().getPath();
        return path != null && (path.contains("eyes") || path.contains("emissive"));
    }
}
