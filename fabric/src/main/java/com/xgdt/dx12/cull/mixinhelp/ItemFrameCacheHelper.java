package com.xgdt.dx12.cull.mixinhelp;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.cull.ItemFrameCullPolicy;
import com.xgdt.dx12.entity.StaticItemFrameCache;
import com.xgdt.dx12.entity.StaticItemFrameCache.CachedFrameState;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.entity.state.ItemFrameRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

/**
 * Per-{@code ItemFrameRenderer} throttle table, snapshot store, and submit culling helper.
 */
public final class ItemFrameCacheHelper {

    public static final int CULL_WHOLE = 1;
    public static final int CULL_ITEM = 1 << 1;
    public static final int CULL_MAP = 1 << 2;

    private static final double NEAR_DIST_SQ = 16.0D * 16.0D;
    private static final int MAX_THROTTLE_ENTRIES = StaticItemFrameCache.MAX_ENTRIES;

    private final Int2LongOpenHashMap lastValidatedPerfTick = new Int2LongOpenHashMap();
    private final Int2IntOpenHashMap lastValidatedEntityTick = new Int2IntOpenHashMap();
    private final Int2ObjectOpenHashMap<CachedFrameState> lastValidatedEntry = new Int2ObjectOpenHashMap<>();
    private int lastValidatedEpoch = -1;

    public static double computeDistSq(Minecraft mc, double x, double y, double z) {
        if (mc.gameRenderer != null) {
            Camera camera = mc.gameRenderer.mainCamera();
            if (camera != null && camera.isInitialized()) {
                Vec3 camPos = camera.position();
                double dx = x - camPos.x();
                double dy = y - camPos.y();
                double dz = z - camPos.z();
                return dx * dx + dy * dy + dz * dz;
            }
        }
        return 0.0D;
    }

    public void syncEpoch(int cacheEpoch) {
        if (this.lastValidatedEpoch != cacheEpoch) {
            this.lastValidatedEpoch = cacheEpoch;
            this.lastValidatedPerfTick.defaultReturnValue(Long.MIN_VALUE);
            this.lastValidatedEntityTick.defaultReturnValue(Integer.MIN_VALUE);
            this.lastValidatedPerfTick.clear();
            this.lastValidatedEntityTick.clear();
            this.lastValidatedEntry.clear();
        }
    }

    /**
     * Distant static frames skip expensive {@code getPackedLightCoords} + {@code isSameItemSameComponents}
     * re-validation until {@code PerfClock.tick} or {@code entity.tickCount} advances (or cheap identity fields change).
     */
    public CachedFrameState lookupThrottled(
            double distSq,
            int entityId,
            long perfTick,
            int entityTick,
            int cacheEpoch,
            Object level,
            double x,
            double y,
            double z,
            Direction direction,
            int rotation,
            boolean isGlowFrame,
            boolean isInvisible,
            int itemCount,
            ItemStack stack) {
        if (distSq < NEAR_DIST_SQ) {
            return null;
        }
        CachedFrameState prev = this.lastValidatedEntry.get(entityId);
        if (prev != null
                && this.lastValidatedPerfTick.get(entityId) == perfTick
                && this.lastValidatedEntityTick.get(entityId) == entityTick
                && prev.epoch == cacheEpoch
                && prev.level == level
                && prev.x == x
                && prev.y == y
                && prev.z == z
                && prev.direction == direction
                && prev.rotation == rotation
                && prev.isGlowFrame == isGlowFrame
                && prev.isInvisible == isInvisible
                && prev.outlineColor == 0
                && prev.itemCount == itemCount
                && prev.itemSnapshot instanceof ItemStack prevStack
                && prevStack.getItem() == stack.getItem()) {
            return prev;
        }
        return null;
    }

    public CachedFrameState validateAndRecord(
            int entityId,
            Object level,
            double x,
            double y,
            double z,
            Direction direction,
            int rotation,
            boolean isGlowFrame,
            boolean isInvisible,
            int lightCoords,
            ItemStack stack,
            int itemCount,
            long perfTick,
            int entityTick) {
        CachedFrameState cached = StaticItemFrameCache.getIfValid(
            entityId, level, x, y, z, direction, rotation, isGlowFrame, isInvisible,
            lightCoords, 0, stack, itemCount, ItemFrameStateHandles.ITEM_EQUALS
        );
        if (cached == null) {
            this.removeValidated(entityId);
            return null;
        }
        if (this.lastValidatedEntry.size() >= MAX_THROTTLE_ENTRIES
                && !this.lastValidatedEntry.containsKey(entityId)) {
            this.lastValidatedPerfTick.clear();
            this.lastValidatedEntityTick.clear();
            this.lastValidatedEntry.clear();
        }
        this.lastValidatedEntry.put(entityId, cached);
        this.lastValidatedPerfTick.put(entityId, perfTick);
        this.lastValidatedEntityTick.put(entityId, entityTick);
        return cached;
    }

    public static void populateRenderState(
            ItemFrame entity,
            ItemFrameRenderState state,
            CachedFrameState cached,
            double x,
            double y,
            double z,
            Direction direction,
            int rotation,
            boolean isGlowFrame,
            boolean isInvisible,
            int entityTick,
            float partialTick,
            double distSq,
            int lightCoords) {
        state.entityType = entity.getType();
        state.x = x;
        state.y = y;
        state.z = z;
        state.isInvisible = isInvisible;
        state.ageInTicks = entityTick + partialTick;
        state.boundingBoxWidth = entity.getBbWidth();
        state.boundingBoxHeight = entity.getBbHeight();
        state.eyeHeight = entity.getEyeHeight();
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
            ItemFrameStateHandles.copyBlockModel(cachedModel, state.frameModel);
        } else {
            state.frameModel.clear();
        }
        if (cached.itemRenderPayload instanceof ItemStackRenderState cachedItem) {
            ItemFrameStateHandles.copyItemStack(cachedItem, state.item);
        } else {
            state.item.clear();
        }
    }

    public void storeExtracted(ItemFrame entity, ItemFrameRenderState state) {
        if (state.mapId != null || state.outlineColor != 0 || state.item.isAnimated()
                || state.displayFireAnimation || state.nameTag != null) {
            return;
        }
        ItemStack stack = entity.getItem();
        BlockModelRenderState modelSnapshot = null;
        if (!state.frameModel.isEmpty()) {
            modelSnapshot = new BlockModelRenderState();
            ItemFrameStateHandles.copyBlockModel(state.frameModel, modelSnapshot);
        }
        ItemStackRenderState itemSnapshot = null;
        if (!state.item.isEmpty()) {
            itemSnapshot = new ItemStackRenderState();
            ItemFrameStateHandles.copyItemStack(state.item, itemSnapshot);
        }

        ItemStack stackCopy = stack.isEmpty() ? ItemStack.EMPTY : stack.copy();
        int entityId = entity.getId();
        StaticItemFrameCache.put(new CachedFrameState(
            entityId,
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
            itemSnapshot
        ));
        this.removeValidated(entityId);
    }

    public static int evaluateSubmitCull(ItemFrameRenderState state, CameraRenderState cameraRenderState) {
        if (state == null) {
            return 0;
        }
        if (state.isInvisible
                && state.mapId == null
                && state.item.isEmpty()
                && state.nameTag == null
                && state.scoreText == null) {
            return CULL_WHOLE;
        }
        Dx12Config cfg = Dx12Config.getInstance();
        int lodDist = cfg.getItemFrameLodDist();
        boolean lodEnabled = cfg.isItemFrameLod();
        boolean hasMap = state.mapId != null;
        boolean hasOutline = state.outlineColor != 0;
        boolean hasNameTag = state.nameTag != null || state.scoreText != null;
        if (ItemFrameCullPolicy.shouldSkipFrameLod(
                lodEnabled, lodDist, state.distanceToCameraSq, hasMap, hasOutline, hasNameTag)) {
            return CULL_WHOLE;
        }
        boolean behindPlane = false;
        if (state.direction != null && cameraRenderState != null && cameraRenderState.pos != null) {
            Vec3 camPos = cameraRenderState.pos;
            behindPlane = ItemFrameCullPolicy.isBehindFramePlane(
                cfg.isItemFrameBackfaceCull(),
                state.isInvisible,
                state.x,
                state.y,
                state.z,
                state.direction.getStepX(),
                state.direction.getStepY(),
                state.direction.getStepZ(),
                camPos.x,
                camPos.y,
                camPos.z
            );
        }
        int mask = behindPlane ? CULL_MAP : 0;
        if (behindPlane || ItemFrameCullPolicy.shouldSkipItemLod(
                lodEnabled, lodDist, state.distanceToCameraSq, hasOutline)) {
            mask |= CULL_ITEM;
        }
        return mask;
    }

    private void removeValidated(int entityId) {
        this.lastValidatedEntry.remove(entityId);
        this.lastValidatedPerfTick.remove(entityId);
        this.lastValidatedEntityTick.remove(entityId);
    }
}
