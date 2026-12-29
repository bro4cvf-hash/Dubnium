package com.xgdt.dx12.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.config.Dx12Config;
import java.nio.ByteBuffer;
import java.util.Map;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;

/**
 * Retained static block entity instance cache for pre-baked 64B {@link GpuEntityManager} records
 * (single/double chests, ender chests, closed shulker boxes, idle bells, skulls, lecterns).
 * Cache hits emit directly with {@code +(wx - camX, wy - camY, wz - camZ)}, skipping extraction,
 * submit, {@code setupAnim}, texture lookup, and {@code ModelPart} traversal.
 */
public final class StaticBlockEntityCache {

    public static final int MAX_ENTRIES = 65536;
    public static final int MAX_PENDING = 8192;
    public static final int MAX_PARTS_PER_BE = 64;
    public static final int PART_BYTES = GpuEntityManager.PART_INSTANCE_BYTES;
    public static final long DECORATED_POT_SETTLE_TICKS = 20L;

    // Row-major 4x3 affine matrix translation offsets inside GpuDynamicPartInstance (64B).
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

    private static final float POSE_QUANTIZE_SCALE = 16.0f;
    private static final long COORD_MASK_21 = (1L << 21) - 1L;
    private static final int COORD_BIAS_21 = 1 << 20;

    private static final StaticBlockEntityCache INSTANCE = new StaticBlockEntityCache();

    // Fast-path flags checked on the hot render path before touching any map.
    private static boolean hasPendingPosFlag = false;
    private static boolean hasPendingPoseFlag = false;
    private static boolean capturingFlag = false;

    public static StaticBlockEntityCache getInstance() { return INSTANCE; }
    public static boolean hasPendingPos() { return hasPendingPosFlag; }
    public static boolean hasPendingPose() { return hasPendingPoseFlag; }
    public static boolean isCapturing() { return capturingFlag; }

    static void setHasPendingPosFlag(boolean value) { hasPendingPosFlag = value; }
    static void setHasPendingPoseFlag(boolean value) { hasPendingPoseFlag = value; }
    static void setCapturingFlag(boolean value) { capturingFlag = value; }
    static void setFastPathFlags(boolean pendingPos, boolean pendingPose, boolean capturing) {
        hasPendingPosFlag = pendingPos;
        hasPendingPoseFlag = pendingPose;
        capturingFlag = capturing;
    }

    /** Duck interface mixed onto {@code BlockEntity} via {@code BlockEntityCullBoxMixin} for O(1) entry hits. */
    public interface EntryHolder {
        CachedEntry dx12$getStaticBeEntry();
        void dx12$setStaticBeEntry(CachedEntry entry);
    }

    public static final class CachedEntry {
        public final long posKey;
        public final int wx, wy, wz, lightPacked, epoch, storeEpoch, modelTypeTag, partCount, uniformPass;
        public final Object blockState;
        public final boolean xmasFlag;
        public final byte[] records;
        public final int[] passes;
        public final float[] baseTx, baseTy, baseTz;
        boolean valid = true;
        Object neighborChest, neighborState;
        StaticBlockEntitySectionBatch sectionBatch;
        long selfSectionKey, neighborSectionKey, lastAccessFrame;
        int selfLightGen, neighborLightGen;

        CachedEntry(long posKey, int wx, int wy, int wz, Object blockState,
                    int lightPacked, boolean xmasFlag, int epoch, int storeEpoch, int modelTypeTag,
                    byte[] records, int[] passes, int partCount) {
            this.posKey = posKey; this.wx = wx; this.wy = wy; this.wz = wz;
            this.blockState = blockState; this.lightPacked = lightPacked; this.xmasFlag = xmasFlag;
            this.epoch = epoch; this.storeEpoch = storeEpoch; this.modelTypeTag = modelTypeTag;
            this.records = records; this.passes = passes; this.partCount = partCount;
            int uPass = (partCount > 0 && passes != null && passes.length > 0) ? passes[0] : -1;
            this.baseTx = new float[partCount]; this.baseTy = new float[partCount]; this.baseTz = new float[partCount];
            for (int i = 0; i < partCount; i++) {
                if (passes[i] != uPass) uPass = -1;
                int base = i * PART_BYTES;
                this.baseTx[i] = getFloatLE(records, base + OFF_M03);
                this.baseTy[i] = getFloatLE(records, base + OFF_M13);
                this.baseTz[i] = getFloatLE(records, base + OFF_M23);
            }
            this.uniformPass = uPass;
        }
        public void markInvalid() { this.valid = false; this.neighborChest = null; this.neighborState = null; }
        public boolean isValid() { return this.valid; }
        public boolean matches(Object state, int light, boolean xmas, int curEpoch) {
            return this.valid && this.blockState == state && this.lightPacked == light
                && this.xmasFlag == xmas && this.epoch == curEpoch;
        }
    }

    private final StaticBlockEntityStore store = new StaticBlockEntityStore();
    private final StaticBlockEntityCapture capture = new StaticBlockEntityCapture(this);
    private Object currentLevel;
    private int cachedEpoch = 1;
    private long lastFrameSerial = 0L;
    private boolean frameXmasFlag = false;
    private long lastSecKey = Long.MIN_VALUE;
    private int lastSecGen = 0;
    private long statHits, statMisses, statCaptures, statEmittedParts;

    public StaticBlockEntityCache() {}

    // Pure static helpers (safe to unit-test without Minecraft bootstrap)
    public static long packChunkKey(int chunkX, int chunkZ) {
        return (((long) chunkX) << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    public static long packPoseKey(float tx, float ty, float tz) {
        long qx = ((long) Math.round(tx * POSE_QUANTIZE_SCALE) + COORD_BIAS_21) & COORD_MASK_21;
        long qy = ((long) Math.round(ty * POSE_QUANTIZE_SCALE) + COORD_BIAS_21) & COORD_MASK_21;
        long qz = ((long) Math.round(tz * POSE_QUANTIZE_SCALE) + COORD_BIAS_21) & COORD_MASK_21;
        return (qx << 42) | (qy << 21) | qz;
    }

    public static long packPoseKey(float tx, float ty, float tz, float m00, float m02, float m20, float m22) {
        long h = packPoseKey(tx, ty, tz);
        h = h * 0x9E3779B97F4A7C15L ^ (long) Math.round(m00 * 16.0f);
        h = h * 0xBF58476D1CE4E5B9L ^ (long) Math.round(m02 * 16.0f);
        h = h * 0x94D049BB133111EBL ^ (long) Math.round(m20 * 16.0f);
        h = h * 0xD6E8FEB86659FD93L ^ (long) Math.round(m22 * 16.0f);
        return h;
    }

    public static boolean isChestEligible(boolean isSingle, float openNess) { return isSingle && openNess == 0.0f; }
    public static boolean isDoubleChestEligible(float selfOpenNess, float neighborOpenNess) {
        return selfOpenNess == 0.0f && neighborOpenNess == 0.0f;
    }
    public static boolean isSkullEligible(boolean isPlayerSkull, boolean isPowered, float animAt0, float animAt1) {
        return !isPlayerSkull && !isPowered && animAt0 == animAt1;
    }
    public static boolean isShulkerEligible(boolean isClosed, float progress) { return isClosed && progress == 0.0f; }
    public static boolean isBellEligible(boolean shaking) { return !shaking; }
    public static boolean isLecternEligible(boolean hasBook) { return hasBook; }
    public static boolean isDecoratedPotEligible(boolean hasWobbleStyle, long wobbleStartedAtTick, long gameTime) {
        return !hasWobbleStyle || wobbleStartedAtTick == 0L || (gameTime - wobbleStartedAtTick) >= DECORATED_POT_SETTLE_TICKS;
    }
    public static boolean canCommitLightKey(int lookupLight, int submitLight) { return lookupLight == submitLight; }
    public static void subtractOrigin(byte[] records, int partCount, float ox, float oy, float oz) {
        for (int i = 0; i < partCount; i++) {
            int base = i * PART_BYTES;
            putFloatLE(records, base + OFF_M03, getFloatLE(records, base + OFF_M03) - ox);
            putFloatLE(records, base + OFF_M13, getFloatLE(records, base + OFF_M13) - oy);
            putFloatLE(records, base + OFF_M23, getFloatLE(records, base + OFF_M23) - oz);
        }
    }
    public static float getFloatLE(byte[] buf, int off) {
        return Float.intBitsToFloat((buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16) | ((buf[off + 3] & 0xFF) << 24));
    }
    public static void putFloatLE(byte[] buf, int off, float value) {
        int bits = Float.floatToRawIntBits(value);
        buf[off] = (byte) (bits & 0xFF); buf[off + 1] = (byte) ((bits >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((bits >>> 16) & 0xFF); buf[off + 3] = (byte) ((bits >>> 24) & 0xFF);
    }

    public int size() { return this.store.size(); } public int getChunkCount() { return this.store.getChunkCount(); } public int getStoreEpoch() { return this.store.getStoreEpoch(); }
    public boolean invalidate(long posKey) { return this.store.invalidate(posKey); }
    public void onBlockEntityRemoved(CachedEntry entry) { this.store.enqueueRemoval(entry); } public void invalidatePosLater(long posKey) { this.store.enqueueRemovedPos(posKey); StaticBlockEntitySectionSkip.getInstance().enqueueDirtySectionForBlockPos(posKey); }
    public void evictChunkLater(int cx, int cz) { this.store.enqueueEvictChunk(cx, cz); StaticBlockEntitySectionSkip.getInstance().enqueueDirtyChunk(cx, cz); } public void flushPendingNativeSync(GpuEntityManager mgr) { this.store.flushPendingNativeSync(mgr, (Level) this.currentLevel); }
    public int evictChunk(int chunkX, int chunkZ) { return this.store.evictChunk(chunkX, chunkZ); } public boolean evictOldestEntry() { return this.store.evictOldestEntry(); }
    StaticBlockEntitySectionBatch getSectionBatch(long key) { return this.store.getSectionBatch(key); } void invalidateSectionSkipForChunk(int cx, int cz) { this.store.invalidateSectionSkipForChunk(cx, cz); } boolean getFrameXmasFlag() { return this.frameXmasFlag; }
    void ensureCapacityFor(long posKey) { this.store.ensureCapacityFor(posKey); } public void clear() { this.store.clear(); this.capture.clearPending(this == INSTANCE); StaticBlockEntitySectionSkip.getInstance().clear(); }
    public CachedEntry getMatching(long posKey, Object blockState, int lightPacked, boolean xmasFlag, int epoch) { return this.store.getMatching(posKey, blockState, lightPacked, xmasFlag, epoch, this.lastFrameSerial); }
    public Map<String, Object> snapshotStats() { Map<String, Object> m = this.store.snapshotStats(this.statHits, this.statMisses, this.statCaptures, this.statEmittedParts); StaticBlockEntitySectionSkip.getInstance().appendStats(m); return m; }

    public boolean put(long posKey, int wx, int wy, int wz, Object blockState,
                       int lightPacked, boolean xmasFlag, int epoch,
                       byte[] records, int[] passes, int partCount) {
        CachedEntry entry = new CachedEntry(posKey, wx, wy, wz, blockState, lightPacked,
            xmasFlag, epoch, this.store.getStoreEpoch(), TAG_NONE, records, passes, partCount);
        return this.store.putEntry(entry, this.lastFrameSerial) != null;
    }

    CachedEntry putFromCapture(StaticBlockEntityEligibility.PendingCapture pc, byte[] records, int[] passes, int partCount) {
        CachedEntry entry = new CachedEntry(pc.posKey, pc.wx, pc.wy, pc.wz, pc.blockState, pc.lightPacked,
            pc.xmasFlag, pc.epoch, this.store.getStoreEpoch(), pc.modelTypeTag, records, passes, partCount);
        entry.neighborChest = pc.neighborChest; entry.neighborState = pc.neighborState;
        entry.selfSectionKey = pc.selfSectionKey; entry.neighborSectionKey = pc.neighborSectionKey;
        entry.selfLightGen = pc.selfLightGen; entry.neighborLightGen = pc.neighborLightGen;
        CachedEntry saved = this.store.putEntry(entry, this.lastFrameSerial);
        if (saved != null) this.statCaptures++;
        return saved;
    }

    public void syncFrameAndEpoch(long frameSerial, int epoch) {
        if (this.cachedEpoch != epoch) {
            clear();
            this.cachedEpoch = epoch;
            this.lastFrameSerial = frameSerial;
            this.lastSecKey = Long.MIN_VALUE;
            return;
        }
        if (this.lastFrameSerial != frameSerial) {
            this.store.drainPendingRemovals();
            this.capture.clearPending(this == INSTANCE);
            this.lastFrameSerial = frameSerial;
            this.lastSecKey = Long.MIN_VALUE;
            this.frameXmasFlag = StaticBlockEntityEligibility.cachedXmasTextures();
        }
    }

    private int getSectionGenCached(long secKey) {
        if (secKey == this.lastSecKey) return this.lastSecGen;
        int gen = BlockEntityLightCache.getGenerationByKey(secKey);
        this.lastSecKey = secKey;
        this.lastSecGen = gen;
        return gen;
    }

    public boolean tryEmitOrPrepare(
        BlockEntity blockEntity, float partialTick,
        ModelFeatureRenderer.CrumblingOverlay crumblingOverlay,
        boolean hasOutline, Vec3 cameraPos, GpuEntityManager mgr
    ) {
        if (!Dx12Config.getInstance().isStaticBeCache() || !GpuEntityConfig.shouldUseGpuEntities()
                || !mgr.isInFrame() || cameraPos == null || crumblingOverlay != null || hasOutline) {
            if (blockEntity != null && (crumblingOverlay != null || hasOutline)) {
                invalidate(blockEntity.getBlockPos().asLong());
                if (blockEntity instanceof EntryHolder h) h.dx12$setStaticBeEntry(null);
            }
            return false;
        }
        Level level = blockEntity.getLevel();
        if (level == null) return false;
        if (this.currentLevel != level) { clear(); this.currentLevel = level; }
        int epoch = mgr.getCacheEpoch(); long frameSerial = mgr.getFrameSerial(); syncFrameAndEpoch(frameSerial, epoch);

        BlockPos pos = blockEntity.getBlockPos();
        long posKey = pos.asLong();
        BlockState state = blockEntity.getBlockState();
        boolean fastLight = BlockEntityLightCache.isFastSectionGenUsable(level);
        EntryHolder holder = (blockEntity instanceof EntryHolder h) ? h : null;
        CachedEntry fast = tryFastHolderHit(holder, blockEntity, level, pos, posKey, state, partialTick, epoch, fastLight);
        if (fast != null) {
            this.statHits++;
            StaticBlockEntitySectionBatch batch = fast.sectionBatch;
            if (batch != null) {
                if (batch.ensureNativeUploaded(mgr)) {
                    batch.lastEmitFrame = frameSerial;
                    return true;
                }
                if (batch.lastEmitFrame == frameSerial && !batch.dirty) return true;
                if (batch.rebuildIfDirty() && mgr.emitSectionBatch(batch,
                        (float) (batch.ox - cameraPos.x), (float) (batch.oy - cameraPos.y), (float) (batch.oz - cameraPos.z))) {
                    batch.lastEmitFrame = frameSerial;
                    this.statEmittedParts += batch.partCount;
                    return true;
                }
            }
            this.statEmittedParts += fast.partCount;
            return mgr.emitPrebakedEntry(fast, (float) (fast.wx - cameraPos.x), (float) (fast.wy - cameraPos.y), (float) (fast.wz - cameraPos.z));
        }
        StaticBlockEntityEligibility.ResolvedMeta meta = this.capture.resolvedMeta;
        if (!StaticBlockEntityEligibility.resolveModelTypeAndLight(
                blockEntity, level, pos, state, partialTick, fastLight, this.capture.scratchPos, meta)) {
            invalidate(posKey);
            if (holder != null) holder.dx12$setStaticBeEntry(null);
            return false;
        }
        CachedEntry hit = getMatching(posKey, state, meta.lightPacked, meta.xmasFlag, epoch);
        if (hit != null) {
            if (holder != null) holder.dx12$setStaticBeEntry(hit);
            this.statHits++;
            StaticBlockEntitySectionBatch b = hit.sectionBatch;
            if (b != null && (b.ensureNativeUploaded(mgr) || (b.lastEmitFrame == frameSerial && !b.dirty))) {
                b.lastEmitFrame = frameSerial; return true;
            }
            this.statEmittedParts += hit.partCount;
            return mgr.emitPrebakedEntry(hit, (float) (hit.wx - cameraPos.x), (float) (hit.wy - cameraPos.y), (float) (hit.wz - cameraPos.z));
        }
        this.statMisses++;
        this.capture.stagePendingPos(blockEntity, posKey, pos, state, meta, epoch, frameSerial, cameraPos);
        return false;
    }

    private CachedEntry tryFastHolderHit(
            EntryHolder holder, BlockEntity be, Level level, BlockPos pos,
            long posKey, BlockState state, float partialTick, int epoch, boolean fastLight) {
        if (holder == null) return null;
        CachedEntry e = holder.dx12$getStaticBeEntry();
        if (e == null || !e.valid || e.storeEpoch != this.store.getStoreEpoch()
                || e.epoch != epoch || e.posKey != posKey || e.blockState != state
                || (e.modelTypeTag == TAG_CHEST && e.xmasFlag != this.frameXmasFlag)
                || !StaticBlockEntityEligibility.validateFastHit(be, state, e, partialTick)) {
            return null;
        }
        if (fastLight && getSectionGenCached(e.selfSectionKey) == e.selfLightGen
                && (e.neighborChest == null || getSectionGenCached(e.neighborSectionKey) == e.neighborLightGen)) {
            return e;
        }
        return this.store.recheckEntryLight(e, level, pos, fastLight, this::getSectionGenCached) ? e : null;
    }

    public void onBlockEntitySubmit(BlockEntityRenderState state, PoseStack poseStack, Vec3 cameraPos) {
        this.capture.onBlockEntitySubmit(state, poseStack, cameraPos, this.lastFrameSerial, this.cachedEpoch);
    }
    public boolean beginModelCapture(Matrix4fc submitPose) {
        return this.capture.beginModelCapture(submitPose, this == INSTANCE, this.lastFrameSerial, this.cachedEpoch);
    }
    public void recordCapturedPart(ByteBuffer src, int srcOffset, int pass) {
        this.capture.recordCapturedPart(src, srcOffset, pass);
    }
    public void finishModelCapture(boolean success) {
        this.capture.finishModelCapture(success, this == INSTANCE, this.lastFrameSerial, this.cachedEpoch);
    }

    // Package-private test hook for verifying pendingByPose capture invariants without MC bootstrap.
    void stagePendingPoseForTest(long posKey, int wx, int wy, int wz, Object state,
                                 int lightPacked, boolean xmasFlag, int epoch, long frameSerial,
                                 int modelTypeTag, float tx, float ty, float tz) {
        this.capture.stagePendingPoseForTest(posKey, wx, wy, wz, state, lightPacked, xmasFlag,
            epoch, frameSerial, modelTypeTag, tx, ty, tz);
    }

    void stagePendingPoseWithBasisForTest(long posKey, int wx, int wy, int wz, Object state,
                                          int lightPacked, boolean xmasFlag, int epoch, long frameSerial,
                                          int modelTypeTag, float tx, float ty, float tz,
                                          float m00, float m02, float m20, float m22) {
        this.capture.stagePendingPoseWithBasisForTest(posKey, wx, wy, wz, state, lightPacked, xmasFlag,
            epoch, frameSerial, modelTypeTag, tx, ty, tz, m00, m02, m20, m22);
    }
}
