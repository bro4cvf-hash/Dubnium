package com.xgdt.dx12.entity.mixinhelp;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.entity.GpuEntityConfig;
import com.xgdt.dx12.entity.GpuEntityManager;
import com.xgdt.dx12.entity.StaticBlockEntityCache;
import com.xgdt.dx12.entity.mixinhelp.RenderTypeMetaCache.CachedMeta;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.resources.Identifier;

/**
 * Runtime capture helper for {@code ModelFeatureRendererGpuMixin}.
 */
public final class ModelFeatureCaptureHelper {

    public static final int OUTCOME_SKIPPED = 0;
    public static final int OUTCOME_CAPTURED = 1;
    public static final int OUTCOME_FALLBACK_ANIM_DONE = 2;

    public static GpuEntityManager resolveGroupManager(TextureManager texMgr) {
        if (!RenderTypeMetaCache.HANDLES_READY
                || texMgr == null
                || GpuEntityConfig.isInHandPass()
                || GpuEntityConfig.isOffscreenOrGuiPass()
                || !GpuEntityConfig.shouldUseGpuEntities()) {
            return null;
        }
        GpuEntityManager mgr = GpuEntityManager.getInstance();
        if (mgr.isInFrame() && Dx12Device.sharedEncoder() != null && mgr.ensureInitialized()) {
            return mgr;
        }
        return null;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static <S> int tryCaptureModel(
            ModelFeatureRenderer.Submit<S> submit,
            boolean groupCaptureEnabled,
            TextureManager texMgr,
            GpuEntityManager mgr) {
        UvMapping uvMapping = submit.uvMapping();
        if (uvMapping != null && !(uvMapping instanceof TextureAtlasSprite)) {
            recordSkip(false);
            return OUTCOME_SKIPPED;
        }
        TextureAtlasSprite sprite = (TextureAtlasSprite) uvMapping;
        boolean hasSprite = sprite != null;
        if (!groupCaptureEnabled || submit.sheetedDecalPose() != null) {
            recordSkip(hasSprite);
            return OUTCOME_SKIPPED;
        }

        CachedMeta meta = RenderTypeMetaCache.getOrCacheMeta(submit.renderType());
        if (meta.flags < 0 || (!hasSprite && meta.sampler0 == null)) {
            recordSkip(hasSprite);
            return OUTCOME_SKIPPED;
        }

        AbstractTexture texture = resolveTexture(texMgr, sprite, hasSprite, meta.sampler0);
        if (texture == null) {
            recordSkip(hasSprite);
            return OUTCOME_SKIPPED;
        }
        GpuTextureView view = texture.getTextureView();
        if (!(view instanceof Dx12GpuTextureView dx12View)) {
            recordSkip(hasSprite);
            return OUTCOME_SKIPPED;
        }
        long texViewHandle = dx12View.handle();
        if (texViewHandle == 0L) {
            recordSkip(hasSprite);
            return OUTCOME_SKIPPED;
        }

        Model model = submit.model();
        if (!mgr.isModelEligible(model)) {
            recordSkip(hasSprite);
            return OUTCOME_SKIPPED;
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
                    model, state, submit.pose().pose(), texViewHandle,
                    submit.lightCoords(), submit.overlayCoords(), submit.tintedColor(),
                    meta.flags | GpuEntityManager.FLAG_SPRITE_UV,
                    sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1()
                );
            } else {
                captured = mgr.tryCaptureModel(
                    model, state, submit.pose().pose(), texViewHandle,
                    submit.lightCoords(), submit.overlayCoords(), submit.tintedColor(),
                    meta.flags
                );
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
            return OUTCOME_CAPTURED;
        }
        recordSkip(hasSprite);
        // Fallback to vanilla prepareModel without calling model.setupAnim(state) a second time.
        return OUTCOME_FALLBACK_ANIM_DONE;
    }

    private static AbstractTexture resolveTexture(
            TextureManager texMgr,
            TextureAtlasSprite sprite,
            boolean hasSprite,
            Identifier sampler0) {
        if (hasSprite) {
            Identifier atlasLoc = sprite.atlasLocation();
            AbstractTexture texture = atlasLoc != null ? texMgr.getTexture(atlasLoc) : null;
            if (texture == null && sampler0 != null) {
                texture = texMgr.getTexture(sampler0);
            }
            return texture;
        }
        return texMgr.getTexture(sampler0);
    }

    private static void recordSkip(boolean hasSprite) {
        if (hasSprite && Dx12RenderProf.ENABLED) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_BLOCK_ENTITIES, 0, 1, 0);
        }
    }

    private ModelFeatureCaptureHelper() {
    }
}
