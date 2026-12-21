package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.cull.mixinhelp.ItemFrameCacheHelper;
import com.xgdt.dx12.cull.mixinhelp.ItemFrameStateHandles;
import com.xgdt.dx12.dx12.PerfClock;
import com.xgdt.dx12.entity.StaticItemFrameCache;
import com.xgdt.dx12.entity.StaticItemFrameCache.CachedFrameState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.ItemFrameRenderer;
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Caches extracted {@link BlockModelRenderState} and {@link ItemStackRenderState}
 * snapshots for stationary, non-map, non-animated item frames to eliminate redundant
 * per-frame model resolution in storage rooms and multiplayer hubs.
 *
 * <p>100% client-side, zero visual changes, always re-checks packed light coords.
 */
@Mixin(ItemFrameRenderer.class)
public abstract class ItemFrameCacheMixin<T extends ItemFrame> extends EntityRenderer<T, ItemFrameRenderState> {

    protected ItemFrameCacheMixin(EntityRendererProvider.Context context) {
        super(context);
    }

    @Unique
    private ItemFrameCacheHelper dx12$cacheHelper;

    @Unique
    private boolean dx12$skipCacheStore;

    @Unique
    private boolean dx12$skipItemContent;

    @Unique
    private boolean dx12$skipMapContent;

    @Unique
    private ItemFrameCacheHelper dx12$getCacheHelper() {
        ItemFrameCacheHelper helper = this.dx12$cacheHelper;
        if (helper == null) {
            helper = new ItemFrameCacheHelper();
            this.dx12$cacheHelper = helper;
        }
        return helper;
    }

    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/entity/decoration/ItemFrame;Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;F)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private void dx12$tryReuseCachedFrameState(
            T entity,
            ItemFrameRenderState state,
            float partialTick,
            CallbackInfo ci) {
        this.dx12$skipCacheStore = false;
        if (!ItemFrameStateHandles.HANDLES_READY || entity == null || state == null) {
            this.dx12$skipCacheStore = true;
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null
                || this.entityRenderDispatcher.crosshairPickEntity == entity
                || entity.displayFireAnimation()
                || mc.shouldEntityAppearGlowing(entity)) {
            this.dx12$skipCacheStore = true;
            return;
        }
        ItemStack stack = entity.getItem();
        if (!stack.isEmpty() && entity.getFramedMapId(stack) != null) {
            this.dx12$skipCacheStore = true;
            return;
        }

        Object level = entity.level();
        Direction direction = entity.getDirection();
        int rotation = entity.getRotation();
        boolean isGlowFrame = entity.is(EntityTypes.GLOW_ITEM_FRAME);
        boolean isInvisible = entity.isInvisible();
        double x = entity.getX();
        double y = entity.getY();
        double z = entity.getZ();
        double distSq = ItemFrameCacheHelper.computeDistSq(mc, x, y, z);

        int entityId = entity.getId();
        int itemCount = stack.isEmpty() ? 0 : stack.getCount();
        long perfTick = PerfClock.tick;
        int entityTick = entity.tickCount;
        int cacheEpoch = StaticItemFrameCache.epoch();

        ItemFrameCacheHelper helper = this.dx12$getCacheHelper();
        helper.syncEpoch(cacheEpoch);

        CachedFrameState cached = helper.lookupThrottled(
            distSq, entityId, perfTick, entityTick, cacheEpoch, level,
            x, y, z, direction, rotation, isGlowFrame, isInvisible, itemCount, stack
        );
        int lightCoords;
        if (cached != null) {
            lightCoords = cached.lightCoords;
        } else {
            lightCoords = this.getPackedLightCoords(entity, partialTick);
            cached = helper.validateAndRecord(
                entityId, level, x, y, z, direction, rotation, isGlowFrame,
                isInvisible, lightCoords, stack, itemCount, perfTick, entityTick
            );
            if (cached == null) {
                return;
            }
        }

        ItemFrameCacheHelper.populateRenderState(
            entity, state, cached, x, y, z, direction, rotation,
            isGlowFrame, isInvisible, entityTick, partialTick, distSq, lightCoords
        );
        ci.cancel();
    }

    @Inject(
            method = "extractRenderState(Lnet/minecraft/world/entity/decoration/ItemFrame;Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;F)V",
            at = @At("RETURN"),
            remap = false
    )
    private void dx12$storeExtractedFrameState(
            T entity,
            ItemFrameRenderState state,
            float partialTick,
            CallbackInfo ci) {
        if (this.dx12$skipCacheStore || !ItemFrameStateHandles.HANDLES_READY || entity == null || state == null) {
            return;
        }
        this.dx12$getCacheHelper().storeExtracted(entity, state);
    }

    @Inject(
            method = "submit(Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private void dx12$skipEmptyInvisibleFrame(
            ItemFrameRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState,
            CallbackInfo ci) {
        int mask = ItemFrameCacheHelper.evaluateSubmitCull(state, cameraRenderState);
        if ((mask & ItemFrameCacheHelper.CULL_WHOLE) != 0) {
            this.dx12$skipItemContent = false;
            this.dx12$skipMapContent = false;
            ci.cancel();
            return;
        }
        this.dx12$skipItemContent = (mask & ItemFrameCacheHelper.CULL_ITEM) != 0;
        this.dx12$skipMapContent = (mask & ItemFrameCacheHelper.CULL_MAP) != 0;
    }

    @Redirect(
            method = "submit(Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/item/ItemStackRenderState;submit(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;III)V"
            ),
            remap = false
    )
    private void dx12$cullFrameItemSubmit(
            ItemStackRenderState itemState,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            int lightCoords,
            int overlayCoords,
            int outlineColor) {
        if (this.dx12$skipItemContent) {
            return;
        }
        itemState.submit(poseStack, collector, lightCoords, overlayCoords, outlineColor);
    }

    @Redirect(
            method = "submit(Lnet/minecraft/client/renderer/entity/state/ItemFrameRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/MapRenderer;render(Lnet/minecraft/client/renderer/state/MapRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;ZI)V"
            ),
            remap = false
    )
    private void dx12$cullFrameMapRender(
            MapRenderer mapRenderer,
            MapRenderState mapState,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            boolean isFullFrame,
            int lightCoords) {
        if (this.dx12$skipMapContent) {
            return;
        }
        mapRenderer.render(mapState, poseStack, collector, isFullFrame, lightCoords);
    }
}
