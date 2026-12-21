package com.xgdt.dx12.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.List;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 8A: zero-visual-loss optimizations in {@link LevelExtractor}:
 * <ul>
 *   <li>Skips the entire entity outline target clear / pass / blit when no extracted entity glows.</li>
 *   <li>Caches {@link Util#getMillis()} once per frame inside {@code extractVisibleBlockEntities}.</li>
 * </ul>
 */
@Mixin(LevelExtractor.class)
public class LevelExtractorPerfMixin {
    @Shadow
    @Final
    private LevelRenderState levelRenderState;

    @Unique
    private long dx12_extractBlockEntityMillis;

    @Unique
    private RenderRegionCache dx12_regionCache;

    @Unique
    private Frustum dx12_particleFrustum;

    @Redirect(
            method = "extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",
            at = @At(value = "NEW", target = "()Lnet/minecraft/client/renderer/chunk/RenderRegionCache;"),
            remap = false)
    private RenderRegionCache dx12_reuseRenderRegionCache() {
        RenderRegionCache cache = this.dx12_regionCache;
        if (cache == null) {
            cache = new RenderRegionCache();
            this.dx12_regionCache = cache;
            return cache;
        }
        Long2ObjectMap<?> map = ((RenderRegionCacheAccessor) cache).dx12$getSectionCopyCache();
        if (!map.isEmpty()) {
            map.clear();
        }
        return cache;
    }

    @Redirect(
            method = "extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",
            at = @At(
                    value = "NEW",
                    target = "(Lnet/minecraft/client/renderer/culling/Frustum;)Lnet/minecraft/client/renderer/culling/Frustum;"),
            remap = false)
    private Frustum dx12_reuseParticleFrustum(Frustum source) {
        Frustum reuse = this.dx12_particleFrustum;
        if (reuse == null) {
            reuse = new Frustum(source);
            this.dx12_particleFrustum = reuse;
            return reuse;
        }
        reuse.set(source);
        return reuse;
    }

    @Inject(
            method = "extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",
            at = @At("RETURN"),
            remap = false)
    private void dx12_clearRenderRegionCache(
            DeltaTracker deltaTracker, Camera camera, float partialTick, CallbackInfo ci) {
        RenderRegionCache cache = this.dx12_regionCache;
        if (cache != null) {
            Long2ObjectMap<?> map = ((RenderRegionCacheAccessor) cache).dx12$getSectionCopyCache();
            if (!map.isEmpty()) {
                map.clear();
            }
        }
    }

    @Inject(method = "shouldShowEntityOutlines", at = @At("RETURN"), cancellable = true, remap = false)
    private void dx12_skipEmptyEntityOutlines(Camera camera, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) {
            return;
        }
        final List<EntityRenderState> states = this.levelRenderState.entityRenderStates;
        for (int i = 0, n = states.size(); i < n; i++) {
            if (states.get(i).appearsGlowing()) {
                return;
            }
        }
        cir.setReturnValue(false);
    }

    @Inject(method = "extractVisibleBlockEntities", at = @At("HEAD"), remap = false)
    private void dx12_cacheBlockEntityMillis(
            Camera camera, float partialTick, LevelRenderState levelRenderState, CallbackInfo ci) {
        this.dx12_extractBlockEntityMillis = Util.getMillis();
    }

    @Redirect(
            method = "extractVisibleBlockEntities",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/Util;getMillis()J"),
            remap = false)
    private long dx12_getCachedBlockEntityMillis() {
        return this.dx12_extractBlockEntityMillis;
    }
}
