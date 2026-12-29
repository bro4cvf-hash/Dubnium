package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.EntityDistanceHelper;
import com.xgdt.dx12.cull.OcclusionCuller;
import com.xgdt.dx12.entity.GpuEntityManager;
import com.xgdt.dx12.entity.StaticBlockEntitySectionSkip;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.List;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.util.Util;
import net.minecraft.world.level.block.entity.BlockEntity;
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
    private Minecraft minecraft;

    @Shadow
    @Final
    private LevelRenderState levelRenderState;

    @Shadow
    private ClientLevel level;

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
            at = @At("HEAD"),
            remap = false)
    private void dx12_beginWorldExtract(
            DeltaTracker deltaTracker, Camera camera, float partialTick, CallbackInfo ci) {
        OcclusionCuller.updateCamera(Minecraft.getInstance());
        GpuEntityManager.getInstance().beginWorldExtractFrame();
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

    @Redirect(
            method = "extractVisibleEntities",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;setViewScale(D)V"),
            remap = false)
    private void dx12_scaleEntityDistanceToChunks(double vanillaScale) {
        int renderDistChunks = this.minecraft.options.getEffectiveRenderDistance();
        double scaling = this.minecraft.options.entityDistanceScaling().get();
        net.minecraft.world.entity.Entity.setViewScale(
                EntityDistanceHelper.computeViewScale(renderDistChunks, scaling));
    }

    // TODO(26.3): shouldShowEntityOutlines is now private static (Camera, PlayerRenderState)Z
    // and cannot read instance field this.levelRenderState.

    @Inject(method = "extractVisibleBlockEntities", at = @At("HEAD"), remap = false)
    private void dx12_cacheBlockEntityMillis(
            Camera camera, float partialTick, LevelRenderState levelRenderState, CallbackInfo ci) {
        this.dx12_extractBlockEntityMillis = Util.getMillis();
        boolean destruction = this.level != null && !this.level.destructionProgress().isEmpty();
        StaticBlockEntitySectionSkip.getInstance().beginExtract(this.level, partialTick, destruction);
    }

    @Redirect(
            method = "extractVisibleBlockEntities",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/chunk/SectionMesh;getRenderableBlockEntities()Ljava/util/List;"),
            remap = false)
    private List<BlockEntity> dx12$filterStaticBlockEntities(SectionMesh mesh) {
        return StaticBlockEntitySectionSkip.getInstance().filterSectionBlockEntities(mesh.getRenderableBlockEntities());
    }

    @Inject(method = "extractVisibleBlockEntities", at = @At("RETURN"), remap = false)
    private void dx12_endExtractVisibleBlockEntities(
            Camera camera, float partialTick, LevelRenderState levelRenderState, CallbackInfo ci) {
        StaticBlockEntitySectionSkip.getInstance().endExtract();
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

    @Redirect(
            method = "extractVisibleBlockEntities",
            at = @At(
                    value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/Long2ObjectMap;get(J)Ljava/lang/Object;"),
            remap = false)
    private Object dx12_skipEmptyDestructionLookup(Long2ObjectMap<?> map, long key) {
        return map.isEmpty() ? null : map.get(key);
    }
}
