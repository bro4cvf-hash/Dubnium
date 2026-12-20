package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.entity.StaticItemFrameCache;
import com.xgdt.dx12.entity.StaticItemFrameCache.CachedFrameState;
import it.unimi.dsi.fastutil.ints.IntList;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.function.BiPredicate;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.ItemFrameRenderer;
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.special.SpecialModelRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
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
    private static final BiPredicate<Object, Object> DX12_ITEM_EQUALS =
            (cached, current) -> {
                if (!(cached instanceof ItemStack a) || !(current instanceof ItemStack b)) {
                    return false;
                }
                if (a.isEmpty() && b.isEmpty()) {
                    return true;
                }
                return ItemStack.isSameItemSameComponents(a, b);
            };

    @Unique
    private static final boolean DX12_HANDLES_READY;

    @Unique private static final VarHandle DX12_BM_PARTS;
    @Unique private static final VarHandle DX12_BM_TRANSFORM;
    @Unique private static final VarHandle DX12_BM_RENDER_TYPE;
    @Unique private static final VarHandle DX12_BM_SPECIAL;
    @Unique private static final VarHandle DX12_BM_SPECIAL_TRANSFORM;
    @Unique private static final VarHandle DX12_BM_TINTS;

    @Unique private static final VarHandle DX12_IS_DISPLAY_CTX;
    @Unique private static final VarHandle DX12_IS_ACTIVE_LAYERS;
    @Unique private static final VarHandle DX12_IS_ANIMATED;
    @Unique private static final VarHandle DX12_IS_OVERSIZED_GUI;
    @Unique private static final VarHandle DX12_IS_CACHED_BBOX;
    @Unique private static final VarHandle DX12_IS_LAYERS;

    @Unique
    private boolean dx12$skipCacheStore;

    static {
        VarHandle bmParts = null;
        VarHandle bmTransform = null;
        VarHandle bmRenderType = null;
        VarHandle bmSpecial = null;
        VarHandle bmSpecialTransform = null;
        VarHandle bmTints = null;

        VarHandle isDisplayCtx = null;
        VarHandle isActiveLayers = null;
        VarHandle isAnimated = null;
        VarHandle isOversizedGui = null;
        VarHandle isCachedBbox = null;
        VarHandle isLayers = null;

        boolean ready = false;
        try {
            MethodHandles.Lookup bmLookup =
                    MethodHandles.privateLookupIn(BlockModelRenderState.class, MethodHandles.lookup());
            bmParts = bmLookup.findVarHandle(BlockModelRenderState.class, "modelParts", List.class);
            bmTransform = bmLookup.findVarHandle(BlockModelRenderState.class, "transformation", Matrix4fc.class);
            bmRenderType = bmLookup.findVarHandle(BlockModelRenderState.class, "renderType", RenderType.class);
            bmSpecial = bmLookup.findVarHandle(BlockModelRenderState.class, "specialRenderer", SpecialModelRenderer.class);
            bmSpecialTransform = bmLookup.findVarHandle(BlockModelRenderState.class, "specialRendererTransformation", Matrix4fc.class);
            bmTints = bmLookup.findVarHandle(BlockModelRenderState.class, "tintLayers", IntList.class);

            MethodHandles.Lookup isLookup =
                    MethodHandles.privateLookupIn(ItemStackRenderState.class, MethodHandles.lookup());
            isDisplayCtx = isLookup.findVarHandle(ItemStackRenderState.class, "displayContext", ItemDisplayContext.class);
            isActiveLayers = isLookup.findVarHandle(ItemStackRenderState.class, "activeLayerCount", int.class);
            isAnimated = isLookup.findVarHandle(ItemStackRenderState.class, "animated", boolean.class);
            isOversizedGui = isLookup.findVarHandle(ItemStackRenderState.class, "oversizedInGui", boolean.class);
            isCachedBbox = isLookup.findVarHandle(ItemStackRenderState.class, "cachedModelBoundingBox", AABB.class);
            Class<?> layerArrayClass = Class.forName(
                    "[Lnet.minecraft.client.renderer.item.ItemStackRenderState$LayerRenderState;");
            isLayers = isLookup.findVarHandle(ItemStackRenderState.class, "layers", layerArrayClass);

            ready = true;
        } catch (Throwable ignored) {
            ready = false;
        }

        DX12_HANDLES_READY = ready;
        DX12_BM_PARTS = bmParts;
        DX12_BM_TRANSFORM = bmTransform;
        DX12_BM_RENDER_TYPE = bmRenderType;
        DX12_BM_SPECIAL = bmSpecial;
        DX12_BM_SPECIAL_TRANSFORM = bmSpecialTransform;
        DX12_BM_TINTS = bmTints;

        DX12_IS_DISPLAY_CTX = isDisplayCtx;
        DX12_IS_ACTIVE_LAYERS = isActiveLayers;
        DX12_IS_ANIMATED = isAnimated;
        DX12_IS_OVERSIZED_GUI = isOversizedGui;
        DX12_IS_CACHED_BBOX = isCachedBbox;
        DX12_IS_LAYERS = isLayers;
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
        if (!DX12_HANDLES_READY || entity == null || state == null) {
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
        int lightCoords = this.getPackedLightCoords(entity, partialTick);
        double x = entity.getX();
        double y = entity.getY();
        double z = entity.getZ();

        CachedFrameState cached = StaticItemFrameCache.getIfValid(
                entity.getId(),
                level,
                x,
                y,
                z,
                direction,
                rotation,
                isGlowFrame,
                isInvisible,
                lightCoords,
                0,
                stack,
                stack.isEmpty() ? 0 : stack.getCount(),
                DX12_ITEM_EQUALS);
        if (cached == null) {
            return;
        }

        state.entityType = entity.getType();
        state.x = x;
        state.y = y;
        state.z = z;
        state.isInvisible = isInvisible;
        state.ageInTicks = entity.tickCount + partialTick;
        state.boundingBoxWidth = entity.getBbWidth();
        state.boundingBoxHeight = entity.getBbHeight();
        state.eyeHeight = entity.getEyeHeight();
        double distSq = 0.0D;
        if (mc.gameRenderer != null) {
            Camera camera = mc.gameRenderer.mainCamera();
            if (camera != null && camera.isInitialized()) {
                Vec3 camPos = camera.position();
                double dx = x - camPos.x();
                double dy = y - camPos.y();
                double dz = z - camPos.z();
                distSq = dx * dx + dy * dy + dz * dz;
            }
        }
        state.distanceToCameraSq = distSq;
        state.isDiscrete = entity.isDiscrete();
        state.displayFireAnimation = false;
        state.passengerOffset = null;
        state.leashStates = null;
        state.nameTag = null;
        state.nameTagAttachment = null;
        state.scoreText = null;
        state.outlineColor = 0;
        state.lightCoords = lightCoords;
        state.direction = direction;
        state.rotation = rotation;
        state.isGlowFrame = isGlowFrame;
        state.mapId = null;

        if (cached.frameModelPayload instanceof BlockModelRenderState cachedModel) {
            dx12$copyBlockModel(cachedModel, state.frameModel);
        } else {
            state.frameModel.clear();
        }
        if (cached.itemRenderPayload instanceof ItemStackRenderState cachedItem) {
            dx12$copyItemStack(cachedItem, state.item);
        } else {
            state.item.clear();
        }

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
        if (this.dx12$skipCacheStore || !DX12_HANDLES_READY || entity == null || state == null) {
            return;
        }
        if (state.mapId != null || state.outlineColor != 0 || state.item.isAnimated()
                || state.displayFireAnimation || state.nameTag != null) {
            return;
        }

        ItemStack stack = entity.getItem();
        BlockModelRenderState modelSnapshot = null;
        if (!state.frameModel.isEmpty()) {
            modelSnapshot = new BlockModelRenderState();
            dx12$copyBlockModel(state.frameModel, modelSnapshot);
        }
        ItemStackRenderState itemSnapshot = null;
        if (!state.item.isEmpty()) {
            itemSnapshot = new ItemStackRenderState();
            dx12$copyItemStack(state.item, itemSnapshot);
        }

        ItemStack stackCopy = stack.isEmpty() ? ItemStack.EMPTY : stack.copy();
        StaticItemFrameCache.put(new CachedFrameState(
                entity.getId(),
                StaticItemFrameCache.epoch(),
                entity.level(),
                state.x,
                state.y,
                state.z,
                state.direction,
                state.rotation,
                state.isGlowFrame,
                state.isInvisible,
                state.lightCoords,
                0,
                stackCopy,
                stackCopy.isEmpty() ? 0 : stackCopy.getCount(),
                modelSnapshot,
                itemSnapshot));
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
        if (state != null
                && state.isInvisible
                && state.mapId == null
                && state.item.isEmpty()
                && state.nameTag == null
                && state.scoreText == null) {
            ci.cancel();
        }
    }

    @Unique
    private static void dx12$copyBlockModel(BlockModelRenderState src, BlockModelRenderState dst) {
        DX12_BM_PARTS.set(dst, DX12_BM_PARTS.get(src));
        DX12_BM_TRANSFORM.set(dst, DX12_BM_TRANSFORM.get(src));
        DX12_BM_RENDER_TYPE.set(dst, DX12_BM_RENDER_TYPE.get(src));
        DX12_BM_SPECIAL.set(dst, DX12_BM_SPECIAL.get(src));
        DX12_BM_SPECIAL_TRANSFORM.set(dst, DX12_BM_SPECIAL_TRANSFORM.get(src));
        DX12_BM_TINTS.set(dst, DX12_BM_TINTS.get(src));
        dst.blockLightCoords = src.blockLightCoords;
    }

    @Unique
    private static void dx12$copyItemStack(ItemStackRenderState src, ItemStackRenderState dst) {
        DX12_IS_DISPLAY_CTX.set(dst, DX12_IS_DISPLAY_CTX.get(src));
        DX12_IS_ACTIVE_LAYERS.set(dst, (int) DX12_IS_ACTIVE_LAYERS.get(src));
        DX12_IS_ANIMATED.set(dst, (boolean) DX12_IS_ANIMATED.get(src));
        DX12_IS_OVERSIZED_GUI.set(dst, (boolean) DX12_IS_OVERSIZED_GUI.get(src));
        DX12_IS_CACHED_BBOX.set(dst, DX12_IS_CACHED_BBOX.get(src));
        DX12_IS_LAYERS.set(dst, DX12_IS_LAYERS.get(src));
    }
}
