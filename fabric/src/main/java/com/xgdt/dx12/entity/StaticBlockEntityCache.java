package com.xgdt.dx12.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.config.Dx12Config;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.blockentity.ShulkerBoxRenderer;
import net.minecraft.client.renderer.blockentity.state.BellRenderState;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState;
import net.minecraft.client.renderer.blockentity.state.LecternRenderState;
import net.minecraft.client.renderer.blockentity.state.ShulkerBoxRenderState;
import net.minecraft.client.renderer.blockentity.state.SkullBlockRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractSkullBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.SkullBlock;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.SkullBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * EBE-style retained static block entity instance cache.
 *
 * <p>Caches pre-baked 96-byte {@link GpuEntityManager} part records for stationary, closed block
 * entities (single and paired double chests, ender chests, closed shulker boxes, idle bells,
 * idle non-player skulls, and lecterns holding a book) with world-origin translation subtracted out.
 * On subsequent frames, cache hits emit directly into
 * {@link GpuEntityManager} pass buffers with {@code +(wx - camX, wy - camY, wz - camZ)},
 * skipping {@code extractRenderState}, {@code submit}, {@code model.setupAnim}, texture lookup,
 * and {@code ModelPart} traversal entirely.
 *
 * <p>MC 26.2 {@code javap} verification for other static block entities:
 * <ul>
 *   <li>{@code AbstractSignRenderer} (standing &amp; hanging signs): only calls {@code submitText};
 *       wood/chain geometry is baked chunk terrain, not {@code ModelFeatureRenderer}.</li>
 *   <li>{@code CampfireRenderer}: only calls {@code ItemStackRenderState.submit} for cooking items;
 *       campfire block geometry is baked chunk terrain.</li>
 *   <li>{@code DecoratedPotRenderer}: calls {@code submitModelPart} 7 times, bypassing
 *       {@code ModelFeatureRenderer}.</li>
 * </ul>
 *
 * <p>Extraction and {@code ModelFeatureRenderer#prepareModel} execute in separate phases in
 * MC 26.2, so cache-miss captures correlate via:
 * {@code tryExtractRenderState} (records {@link PendingCapture} by {@code BlockPos})
 * &rarr; {@code BlockEntityRenderDispatcher#submit} (computes exact post-transform pose key using
 * {@code ChestRenderer.modelTransformation} / {@code ShulkerBoxRenderer.modelTransform})
 * &rarr; {@code ModelFeatureRenderer#prepareModel} (matches exact pose translation and records
 * the exact bytes written by {@link GpuEntityManager}).
 */
public final class StaticBlockEntityCache {

    public static final int MAX_ENTRIES = 8192;
    public static final int MAX_PENDING = 1024;
    public static final int MAX_PARTS_PER_BE = 64;
    public static final int PART_BYTES = GpuEntityManager.PART_INSTANCE_BYTES;
    public static final long DECORATED_POT_SETTLE_TICKS = 20L;

    // Row-major 4x3 affine matrix translation offsets inside GpuEntityPartInstance (96B).
    public static final int OFF_M03 = 12;
    public static final int OFF_M13 = 28;
    public static final int OFF_M23 = 44;

    // Expected model type tags for PendingCapture validation.
    public static final int TAG_NONE = 0;
    public static final int TAG_CHEST = 1;
    public static final int TAG_SHULKER = 2;
    public static final int TAG_BELL = 3;
    public static final int TAG_SKULL = 4;
    public static final int TAG_LECTERN = 5;

    private static final float POSE_MATCH_EPS = 1.0e-4f;
    private static final float POSE_QUANTIZE_SCALE = 16.0f;
    private static final long COORD_MASK_21 = (1L << 21) - 1L;
    private static final int COORD_BIAS_21 = 1 << 20;

    private static final StaticBlockEntityCache INSTANCE = new StaticBlockEntityCache();

    // Fast-path flags checked on the hot render path before touching any map.
    private static boolean hasPendingPosFlag = false;
    private static boolean hasPendingPoseFlag = false;
    private static boolean capturingFlag = false;

    public static StaticBlockEntityCache getInstance() {
        return INSTANCE;
    }

    public static boolean hasPendingPos() {
        return hasPendingPosFlag;
    }

    public static boolean hasPendingPose() {
        return hasPendingPoseFlag;
    }

    public static boolean isCapturing() {
        return capturingFlag;
    }

    public static final class CachedEntry {
        public final long posKey;
        public final int wx;
        public final int wy;
        public final int wz;
        public final Object blockState;
        public final int lightPacked;
        public final boolean xmasFlag;
        public final int epoch;
        public final int partCount;
        public final byte[] records;
        public final int[] passes;
        long lastAccessFrame;

        CachedEntry(long posKey, int wx, int wy, int wz, Object blockState,
                    int lightPacked, boolean xmasFlag, int epoch,
                    byte[] records, int[] passes, int partCount) {
            this.posKey = posKey;
            this.wx = wx;
            this.wy = wy;
            this.wz = wz;
            this.blockState = blockState;
            this.lightPacked = lightPacked;
            this.xmasFlag = xmasFlag;
            this.epoch = epoch;
            this.records = records;
            this.passes = passes;
            this.partCount = partCount;
        }

        public boolean matches(Object state, int light, boolean xmas, int curEpoch) {
            return this.blockState == state
                && this.lightPacked == light
                && this.xmasFlag == xmas
                && this.epoch == curEpoch;
        }
    }

    private static final class PendingCapture {
        long posKey;
        int wx;
        int wy;
        int wz;
        Object blockState;
        int lightPacked;
        boolean xmasFlag;
        int epoch;
        long frameSerial;
        int modelTypeTag;
        float camOx;
        float camOy;
        float camOz;
        float poseTx;
        float poseTy;
        float poseTz;
    }

    private final Long2ObjectLinkedOpenHashMap<CachedEntry> entries = new Long2ObjectLinkedOpenHashMap<>(256);
    private final Long2ObjectOpenHashMap<LongArrayList> chunkIndex = new Long2ObjectOpenHashMap<>(64);
    private final Long2ObjectOpenHashMap<PendingCapture> pendingByPos = new Long2ObjectOpenHashMap<>(64);
    private final Long2ObjectOpenHashMap<PendingCapture> pendingByPose = new Long2ObjectOpenHashMap<>(64);
    private final Matrix4f scratchPose = new Matrix4f();
    private final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();

    private Object currentLevel;
    private int cachedEpoch = 1;
    private long lastFrameSerial = 0L;

    // Active capture scratch buffers (render thread only).
    private PendingCapture activeCapture;
    private byte[] captureBuf = new byte[16 * PART_BYTES];
    private int[] capturePasses = new int[16];
    private int capturePartCount;
    private boolean captureOverflow;

    public StaticBlockEntityCache() {
    }

    // -------------------------------------------------------------------------
    // Pure static helpers (safe to unit-test without Minecraft bootstrap)
    // -------------------------------------------------------------------------

    public static long packChunkKey(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    public static long packPoseKey(float tx, float ty, float tz) {
        long qx = ((long) Math.round(tx * POSE_QUANTIZE_SCALE) + COORD_BIAS_21) & COORD_MASK_21;
        long qy = ((long) Math.round(ty * POSE_QUANTIZE_SCALE) + COORD_BIAS_21) & COORD_MASK_21;
        long qz = ((long) Math.round(tz * POSE_QUANTIZE_SCALE) + COORD_BIAS_21) & COORD_MASK_21;
        return (qx << 42) | (qy << 21) | qz;
    }

    public static boolean isChestEligible(boolean isSingle, float openNess) {
        return isSingle && openNess == 0.0f;
    }

    public static boolean isDoubleChestEligible(float selfOpenNess, float neighborOpenNess) {
        return selfOpenNess == 0.0f && neighborOpenNess == 0.0f;
    }

    public static boolean isSkullEligible(boolean isPlayerSkull, boolean isPowered, float animAt0, float animAt1) {
        return !isPlayerSkull && !isPowered && animAt0 == animAt1;
    }

    public static boolean isShulkerEligible(boolean isClosed, float progress) {
        return isClosed && progress == 0.0f;
    }

    public static boolean isBellEligible(boolean shaking) {
        return !shaking;
    }

    public static boolean isLecternEligible(boolean hasBook) {
        return hasBook;
    }

    /**
     * Kept for pure predicate unit tests. Runtime capture skips {@code DecoratedPotBlockEntity}
     * because {@code DecoratedPotRenderer} submits via {@code submitModelPart}, bypassing
     * {@code ModelFeatureRenderer}.
     */
    public static boolean isDecoratedPotEligible(boolean hasWobbleStyle, long wobbleStartedAtTick, long gameTime) {
        return !hasWobbleStyle || wobbleStartedAtTick == 0L || (gameTime - wobbleStartedAtTick) >= DECORATED_POT_SETTLE_TICKS;
    }

    public static boolean canCommitLightKey(int lookupLight, int submitLight) {
        return lookupLight == submitLight;
    }

    public static void subtractOrigin(byte[] records, int partCount, float ox, float oy, float oz) {
        for (int i = 0; i < partCount; i++) {
            int base = i * PART_BYTES;
            putFloatLE(records, base + OFF_M03, getFloatLE(records, base + OFF_M03) - ox);
            putFloatLE(records, base + OFF_M13, getFloatLE(records, base + OFF_M13) - oy);
            putFloatLE(records, base + OFF_M23, getFloatLE(records, base + OFF_M23) - oz);
        }
    }

    public static float getFloatLE(byte[] buf, int off) {
        int bits = (buf[off] & 0xFF)
            | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16)
            | ((buf[off + 3] & 0xFF) << 24);
        return Float.intBitsToFloat(bits);
    }

    public static void putFloatLE(byte[] buf, int off, float value) {
        int bits = Float.floatToRawIntBits(value);
        buf[off] = (byte) (bits & 0xFF);
        buf[off + 1] = (byte) ((bits >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((bits >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((bits >>> 24) & 0xFF);
    }

    // -------------------------------------------------------------------------
    // Core cache operations (pure, unit-testable)
    // -------------------------------------------------------------------------

    public int size() {
        return this.entries.size();
    }

    public int getChunkCount() {
        return this.chunkIndex.size();
    }

    public CachedEntry getMatching(long posKey, Object blockState, int lightPacked, boolean xmasFlag, int epoch) {
        CachedEntry entry = this.entries.get(posKey);
        if (entry == null) {
            return null;
        }
        if (entry.matches(blockState, lightPacked, xmasFlag, epoch)) {
            this.entries.getAndMoveToLast(posKey);
            entry.lastAccessFrame = this.lastFrameSerial;
            return entry;
        }
        invalidate(posKey);
        return null;
    }

    public boolean put(long posKey, int wx, int wy, int wz, Object blockState,
                       int lightPacked, boolean xmasFlag, int epoch,
                       byte[] records, int[] passes, int partCount) {
        if (partCount <= 0 || records == null || passes == null
                || records.length < partCount * PART_BYTES || passes.length < partCount) {
            return false;
        }
        CachedEntry existing = this.entries.get(posKey);
        if (existing == null && this.entries.size() >= MAX_ENTRIES) {
            return false;
        }
        CachedEntry entry = new CachedEntry(posKey, wx, wy, wz, blockState,
            lightPacked, xmasFlag, epoch, records, passes, partCount);
        entry.lastAccessFrame = this.lastFrameSerial;
        this.entries.putAndMoveToLast(posKey, entry);
        if (existing == null) {
            long chunkKey = packChunkKey(wx >> 4, wz >> 4);
            LongArrayList list = this.chunkIndex.get(chunkKey);
            if (list == null) {
                list = new LongArrayList(4);
                this.chunkIndex.put(chunkKey, list);
            }
            list.add(posKey);
        }
        return true;
    }

    public boolean invalidate(long posKey) {
        CachedEntry removed = this.entries.remove(posKey);
        if (removed == null) {
            return false;
        }
        removeFromChunkIndex(removed);
        return true;
    }

    private void removeFromChunkIndex(CachedEntry removed) {
        long chunkKey = packChunkKey(removed.wx >> 4, removed.wz >> 4);
        LongArrayList list = this.chunkIndex.get(chunkKey);
        if (list != null) {
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.getLong(i) == removed.posKey) {
                    int last = list.size() - 1;
                    if (i != last) {
                        list.set(i, list.getLong(last));
                    }
                    list.removeLong(last);
                    break;
                }
            }
            if (list.isEmpty()) {
                this.chunkIndex.remove(chunkKey);
            }
        }
    }

    public int evictChunk(int chunkX, int chunkZ) {
        long chunkKey = packChunkKey(chunkX, chunkZ);
        LongArrayList list = this.chunkIndex.remove(chunkKey);
        if (list == null || list.isEmpty()) {
            return 0;
        }
        int evicted = 0;
        for (int i = 0, n = list.size(); i < n; i++) {
            if (this.entries.remove(list.getLong(i)) != null) {
                evicted++;
            }
        }
        return evicted;
    }

    /**
     * Evicts the single least-recently-used entry when {@link #entries} is full so a mega-base or
     * post-teleport session without chunk unloads can still cache newly visible block entities.
     */
    public boolean evictOldestEntry() {
        if (this.entries.isEmpty()) {
            return false;
        }
        CachedEntry removed = this.entries.removeFirst();
        if (removed == null) {
            return false;
        }
        removeFromChunkIndex(removed);
        return true;
    }

    public void clear() {
        this.entries.clear();
        this.chunkIndex.clear();
        clearPending();
    }

    private void clearPending() {
        this.pendingByPos.clear();
        this.pendingByPose.clear();
        this.activeCapture = null;
        this.capturePartCount = 0;
        this.captureOverflow = false;
        if (this == INSTANCE) {
            hasPendingPosFlag = false;
            hasPendingPoseFlag = false;
            capturingFlag = false;
        }
    }

    public void syncFrameAndEpoch(long frameSerial, int epoch) {
        if (this.cachedEpoch != epoch) {
            clear();
            this.cachedEpoch = epoch;
            this.lastFrameSerial = frameSerial;
            return;
        }
        if (this.lastFrameSerial != frameSerial) {
            clearPending();
            this.lastFrameSerial = frameSerial;
        }
    }

    // -------------------------------------------------------------------------
    // Runtime hooks (BlockEntityCullingMixin + ModelFeatureRendererGpuMixin)
    // -------------------------------------------------------------------------

    public boolean tryEmitOrPrepare(
        BlockEntity blockEntity,
        float partialTick,
        ModelFeatureRenderer.CrumblingOverlay crumblingOverlay,
        boolean hasOutline,
        Vec3 cameraPos,
        GpuEntityManager mgr
    ) {
        if (!Dx12Config.getInstance().isStaticBeCache()
                || !mgr.isInFrame()
                || cameraPos == null
                || crumblingOverlay != null
                || hasOutline) {
            if (blockEntity != null && (crumblingOverlay != null || hasOutline)) {
                invalidate(blockEntity.getBlockPos().asLong());
            }
            return false;
        }

        Level level = blockEntity.getLevel();
        if (level == null) {
            return false;
        }
        if (this.currentLevel != level) {
            clear();
            this.currentLevel = level;
        }
        int epoch = mgr.getCacheEpoch();
        long frameSerial = mgr.getFrameSerial();
        syncFrameAndEpoch(frameSerial, epoch);

        BlockPos pos = blockEntity.getBlockPos();
        long posKey = pos.asLong();
        BlockState state = blockEntity.getBlockState();
        boolean xmasFlag = false;

        int lightPacked = LightCoordsUtil.getLightCoords(level, pos);
        int modelTypeTag;
        if (blockEntity instanceof ChestBlockEntity chest) {
            if (!state.hasProperty(ChestBlock.TYPE) || !state.hasProperty(ChestBlock.FACING)) {
                invalidate(posKey);
                return false;
            }
            ChestType chestType = state.getValue(ChestBlock.TYPE);
            if (chestType == ChestType.SINGLE) {
                if (!isChestEligible(true, chest.getOpenNess(partialTick))) {
                    invalidate(posKey);
                    return false;
                }
            } else {
                Direction connected = ChestBlock.getConnectedDirection(state);
                this.scratchPos.setWithOffset(pos, connected);
                BlockEntity neighborBe = level.getBlockEntity(this.scratchPos);
                if (!(neighborBe instanceof ChestBlockEntity neighborChest)) {
                    invalidate(posKey);
                    return false;
                }
                BlockState neighborState = neighborChest.getBlockState();
                if (!neighborState.is(state.getBlock())
                        || !neighborState.hasProperty(ChestBlock.TYPE)
                        || !neighborState.hasProperty(ChestBlock.FACING)
                        || neighborState.getValue(ChestBlock.FACING) != state.getValue(ChestBlock.FACING)
                        || neighborState.getValue(ChestBlock.TYPE) != chestType.getOpposite()
                        || !isDoubleChestEligible(chest.getOpenNess(partialTick), neighborChest.getOpenNess(partialTick))) {
                    invalidate(posKey);
                    return false;
                }
                // Matches BrightnessCombiner.acceptDouble(first, second) -> LightCoordsUtil.max(lightA, lightB).
                lightPacked = LightCoordsUtil.max(lightPacked, LightCoordsUtil.getLightCoords(level, this.scratchPos));
            }
            modelTypeTag = TAG_CHEST;
            xmasFlag = ChestRenderer.xmasTextures();
        } else {
            modelTypeTag = getEligibleModelTypeTag(blockEntity, state, partialTick);
            if (modelTypeTag == TAG_NONE) {
                invalidate(posKey);
                return false;
            }
        }
        CachedEntry hit = getMatching(posKey, state, lightPacked, xmasFlag, epoch);
        if (hit != null) {
            float dx = (float) (hit.wx - cameraPos.x);
            float dy = (float) (hit.wy - cameraPos.y);
            float dz = (float) (hit.wz - cameraPos.z);
            return mgr.emitPrebakedInstance(hit.records, hit.passes, hit.partCount, dx, dy, dz);
        }

        if (this.pendingByPos.size() < MAX_PENDING) {
            PendingCapture pc = this.pendingByPos.get(posKey);
            if (pc == null) {
                pc = new PendingCapture();
                this.pendingByPos.put(posKey, pc);
                hasPendingPosFlag = true;
            }
            pc.posKey = posKey;
            pc.wx = pos.getX();
            pc.wy = pos.getY();
            pc.wz = pos.getZ();
            pc.blockState = state;
            pc.lightPacked = lightPacked;
            pc.xmasFlag = xmasFlag;
            pc.epoch = epoch;
            pc.frameSerial = frameSerial;
            pc.modelTypeTag = modelTypeTag;
            pc.camOx = (float) (pc.wx - cameraPos.x);
            pc.camOy = (float) (pc.wy - cameraPos.y);
            pc.camOz = (float) (pc.wz - cameraPos.z);
        }
        return false;
    }

    private static int getEligibleModelTypeTag(
        BlockEntity blockEntity,
        BlockState state,
        float partialTick
    ) {
        if (blockEntity instanceof ChestBlockEntity chest) {
            if (!state.hasProperty(ChestBlock.TYPE)) {
                return TAG_NONE;
            }
            boolean isSingle = state.getValue(ChestBlock.TYPE) == ChestType.SINGLE;
            return isChestEligible(isSingle, chest.getOpenNess(partialTick)) ? TAG_CHEST : TAG_NONE;
        }
        if (blockEntity instanceof EnderChestBlockEntity enderChest) {
            return isChestEligible(true, enderChest.getOpenNess(partialTick)) ? TAG_CHEST : TAG_NONE;
        }
        if (blockEntity instanceof ShulkerBoxBlockEntity shulker) {
            return isShulkerEligible(shulker.isClosed(), shulker.getProgress(partialTick)) ? TAG_SHULKER : TAG_NONE;
        }
        if (blockEntity instanceof BellBlockEntity bell) {
            return isBellEligible(bell.shaking) ? TAG_BELL : TAG_NONE;
        }
        if (blockEntity instanceof LecternBlockEntity lectern) {
            return isLecternEligible(lectern.hasBook()) ? TAG_LECTERN : TAG_NONE;
        }
        if (blockEntity instanceof SkullBlockEntity skull
                && state.getBlock() instanceof AbstractSkullBlock skullBlock) {
            boolean isPlayerSkull = skullBlock.getType() == SkullBlock.Types.PLAYER;
            boolean isPowered = state.hasProperty(SkullBlock.POWERED) && state.getValue(SkullBlock.POWERED);
            return isSkullEligible(isPlayerSkull, isPowered, skull.getAnimation(0.0f), skull.getAnimation(1.0f))
                ? TAG_SKULL
                : TAG_NONE;
        }
        return TAG_NONE;
    }

    public void onBlockEntitySubmit(BlockEntityRenderState state, PoseStack poseStack, Vec3 cameraPos) {
        if (this.pendingByPos.isEmpty() || state.blockPos == null) {
            return;
        }
        PendingCapture pc = this.pendingByPos.remove(state.blockPos.asLong());
        if (this.pendingByPos.isEmpty()) {
            hasPendingPosFlag = false;
        }
        if (pc == null || cameraPos == null
                || pc.frameSerial != this.lastFrameSerial
                || pc.epoch != this.cachedEpoch) {
            return;
        }
        // Keep the exact LightCoordsUtil lookup key; skip caching if the renderer submits a different light value.
        if (!canCommitLightKey(pc.lightPacked, state.lightCoords)) {
            return;
        }
        pc.camOx = (float) (pc.wx - cameraPos.x);
        pc.camOy = (float) (pc.wy - cameraPos.y);
        pc.camOz = (float) (pc.wz - cameraPos.z);

        Matrix4f pose = this.scratchPose.set(poseStack.last().pose());
        if (state instanceof ChestRenderState crs && crs.facing != null) {
            if (pc.modelTypeTag != TAG_CHEST) {
                return;
            }
            pose.mul(ChestRenderer.modelTransformation(crs.facing).getMatrix());
        } else if (state instanceof ShulkerBoxRenderState srs && srs.direction != null) {
            if (pc.modelTypeTag != TAG_SHULKER) {
                return;
            }
            pose.mul(ShulkerBoxRenderer.modelTransform(srs.direction).getMatrix());
        } else if (state instanceof BellRenderState) {
            if (pc.modelTypeTag != TAG_BELL) {
                return;
            }
        } else if (state instanceof LecternRenderState lrs) {
            if (pc.modelTypeTag != TAG_LECTERN || !lrs.hasBook) {
                return;
            }
            // Mirrors LecternRenderer#submit exact PoseStack transform before submitModel(bookModel, BOOK_STATE, ...).
            pose.translate(0.5f, 1.0625f, 0.5f);
            pose.rotateY((float) Math.toRadians(-lrs.yRot));
            pose.rotateZ((float) Math.toRadians(67.5f));
            pose.translate(0.0f, -0.125f, 0.0f);
        } else if (state instanceof SkullBlockRenderState srs && srs.transformation != null) {
            if (pc.modelTypeTag != TAG_SKULL) {
                return;
            }
            pose.mul(srs.transformation.getMatrix());
        } else {
            return;
        }

        pc.poseTx = pose.m30();
        pc.poseTy = pose.m31();
        pc.poseTz = pose.m32();
        long poseKey = packPoseKey(pc.poseTx, pc.poseTy, pc.poseTz);
        if (this.pendingByPose.containsKey(poseKey)) {
            return;
        }
        this.pendingByPose.put(poseKey, pc);
        hasPendingPoseFlag = true;
    }

    public boolean beginModelCapture(Matrix4fc submitPose) {
        if ((!hasPendingPoseFlag && this == INSTANCE) || submitPose == null || this.pendingByPose.isEmpty()) {
            return false;
        }
        float tx = submitPose.m30();
        float ty = submitPose.m31();
        float tz = submitPose.m32();
        long poseKey = packPoseKey(tx, ty, tz);
        PendingCapture pc = this.pendingByPose.get(poseKey);
        if (pc == null) {
            return false;
        }
        if (pc.frameSerial != this.lastFrameSerial || pc.epoch != this.cachedEpoch) {
            this.pendingByPose.remove(poseKey);
            if (this.pendingByPose.isEmpty() && this == INSTANCE) {
                hasPendingPoseFlag = false;
            }
            return false;
        }
        if (Math.abs(pc.poseTx - tx) > POSE_MATCH_EPS
                || Math.abs(pc.poseTy - ty) > POSE_MATCH_EPS
                || Math.abs(pc.poseTz - tz) > POSE_MATCH_EPS) {
            return false;
        }
        this.pendingByPose.remove(poseKey);
        if (this.pendingByPose.isEmpty() && this == INSTANCE) {
            hasPendingPoseFlag = false;
        }
        this.activeCapture = pc;
        this.capturePartCount = 0;
        this.captureOverflow = false;
        if (this == INSTANCE) {
            capturingFlag = true;
        }
        return true;
    }

    public void recordCapturedPart(ByteBuffer src, int srcOffset, int pass) {
        if (this.captureOverflow || this.activeCapture == null) {
            return;
        }
        int idx = this.capturePartCount;
        if (idx >= MAX_PARTS_PER_BE) {
            this.captureOverflow = true;
            return;
        }
        if (idx >= this.capturePasses.length) {
            int newCap = Math.min(MAX_PARTS_PER_BE, this.capturePasses.length * 2);
            this.capturePasses = Arrays.copyOf(this.capturePasses, newCap);
            this.captureBuf = Arrays.copyOf(this.captureBuf, newCap * PART_BYTES);
        }
        int dstOff = idx * PART_BYTES;
        src.get(srcOffset, this.captureBuf, dstOff, PART_BYTES);
        this.capturePasses[idx] = pass;
        this.capturePartCount = idx + 1;
    }

    public void finishModelCapture(boolean success) {
        PendingCapture pc = this.activeCapture;
        int count = this.capturePartCount;
        boolean overflow = this.captureOverflow;
        this.activeCapture = null;
        this.capturePartCount = 0;
        this.captureOverflow = false;
        if (this == INSTANCE) {
            capturingFlag = false;
        }

        if (!success || overflow || pc == null || count <= 0 || count > MAX_PARTS_PER_BE
                || pc.frameSerial != this.lastFrameSerial || pc.epoch != this.cachedEpoch) {
            return;
        }
        if (!this.entries.containsKey(pc.posKey) && this.entries.size() >= MAX_ENTRIES) {
            evictOldestEntry();
        }
        byte[] records = Arrays.copyOf(this.captureBuf, count * PART_BYTES);
        int[] passes = Arrays.copyOf(this.capturePasses, count);
        subtractOrigin(records, count, pc.camOx, pc.camOy, pc.camOz);
        put(pc.posKey, pc.wx, pc.wy, pc.wz, pc.blockState,
            pc.lightPacked, pc.xmasFlag, pc.epoch, records, passes, count);
    }

    // Package-private test hook for verifying pendingByPose capture invariants without MC bootstrap.
    void stagePendingPoseForTest(long posKey, int wx, int wy, int wz, Object state,
                                 int lightPacked, boolean xmasFlag, int epoch, long frameSerial,
                                 int modelTypeTag, float tx, float ty, float tz) {
        PendingCapture pc = new PendingCapture();
        pc.posKey = posKey;
        pc.wx = wx;
        pc.wy = wy;
        pc.wz = wz;
        pc.blockState = state;
        pc.lightPacked = lightPacked;
        pc.xmasFlag = xmasFlag;
        pc.epoch = epoch;
        pc.frameSerial = frameSerial;
        pc.modelTypeTag = modelTypeTag;
        pc.poseTx = tx;
        pc.poseTy = ty;
        pc.poseTz = tz;
        long poseKey = packPoseKey(tx, ty, tz);
        this.pendingByPose.put(poseKey, pc);
    }
}
