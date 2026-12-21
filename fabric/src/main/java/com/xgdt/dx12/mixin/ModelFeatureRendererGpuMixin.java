package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.GpuEntityManager;
import com.xgdt.dx12.entity.mixinhelp.ModelFeatureCaptureHelper;
import java.util.List;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.texture.TextureManager;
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
        GpuEntityManager mgr = ModelFeatureCaptureHelper.resolveGroupManager(texMgr);
        this.dx12_entityMgr = mgr;
        this.dx12_groupCaptureEnabled = (mgr != null);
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

    @Inject(method = "prepareModel", at = @At("HEAD"), cancellable = true, remap = false)
    private <S> void dx12_tryCaptureModel(ModelFeatureRenderer.Submit<S> submit, CallbackInfo ci) {
        this.dx12_setupAnimDone = false;
        int outcome = ModelFeatureCaptureHelper.tryCaptureModel(
            submit, this.dx12_groupCaptureEnabled, this.dx12_textureManager, this.dx12_entityMgr
        );
        if (outcome == ModelFeatureCaptureHelper.OUTCOME_CAPTURED) {
            ci.cancel();
        } else if (outcome == ModelFeatureCaptureHelper.OUTCOME_FALLBACK_ANIM_DONE) {
            this.dx12_setupAnimDone = true;
        }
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
}
