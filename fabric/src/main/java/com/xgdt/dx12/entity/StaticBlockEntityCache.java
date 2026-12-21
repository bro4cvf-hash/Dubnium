package com.xgdt.dx12.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import com.xgdt.dx12.config.Dx12Config;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;

/**
 * EBE-style retained static block entity instance cache.
 *
 * <p>Caches pre-baked 96-byte {@link GpuEntityManager} part records for stationary, closed block
 * entities (single and paired double chests, ender chests, closed shulker boxes, idle bells,
 * idle non-player skulls, and lecterns holding a book) with world-origin translation subtracted out.
 * On subsequent frames, cache hits emit directly into {@link GpuEntityManager} pass buffers with
 * {@code +(wx - camX, wy - camY, wz - camZ)}, skipping {@code extractRenderState}, {@code submit},
 * {@code model.setupAnim}, texture lookup, and {@code ModelPart} traversal entirely.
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
            this.posKey = posKey; this.wx = wx; this.wy = wy; this.wz = wz;
            this.blockState = blockState; this.lightPacked = lightPacked; this.xmasFlag = xmasFlag;
            this.epoch = epoch; this.records = records; this.passes = passes; this.partCount = partCount;
        }

        public boolean matches(Object state, int light, boolean xmas, int curEpoch) {
            return this.blockState == state && this.lightPacked == light
                && this.xmasFlag == xmas && this.epoch == curEpoch;
        }
    }

    private final StaticBlockEntityStore store = new StaticBlockEntityStore();
    private final StaticBlockEntityCapture capture = new StaticBlockEntityCapture(this);

    private Object currentLevel;
    private int cachedEpoch = 1;
    private long lastFrameSerial = 0L;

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

    public static boolean isBellEligible(boolean shaking) { return !shaking; }
    public static boolean isLecternEligible(boolean hasBook) { return hasBook; }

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
        int bits = (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16) | ((buf[off + 3] & 0xFF) << 24);
        return Float.intBitsToFloat(bits);
    }

    public static void putFloatLE(byte[] buf, int off, float value) {
        int bits = Float.floatToRawIntBits(value);
        buf[off] = (byte) (bits & 0xFF);
        buf[off + 1] = (byte) ((bits >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((bits >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((bits >>> 24) & 0xFF);
    }

    // Core cache operations (pure, unit-testable)
    public int size() { return this.store.size(); }
    public int getChunkCount() { return this.store.getChunkCount(); }

    public CachedEntry getMatching(long posKey, Object blockState, int lightPacked, boolean xmasFlag, int epoch) {
        return this.store.getMatching(posKey, blockState, lightPacked, xmasFlag, epoch, this.lastFrameSerial);
    }

    void ensureCapacityFor(long posKey) { this.store.ensureCapacityFor(posKey); }

    public boolean put(long posKey, int wx, int wy, int wz, Object blockState,
                       int lightPacked, boolean xmasFlag, int epoch,
                       byte[] records, int[] passes, int partCount) {
        return this.store.put(posKey, wx, wy, wz, blockState, lightPacked, xmasFlag,
            epoch, records, passes, partCount, this.lastFrameSerial);
    }

    public boolean invalidate(long posKey) { return this.store.invalidate(posKey); }
    public int evictChunk(int chunkX, int chunkZ) { return this.store.evictChunk(chunkX, chunkZ); }

    /**
     * Evicts the single least-recently-used entry when full so a mega-base or post-teleport
     * session without chunk unloads can still cache newly visible block entities.
     */
    public boolean evictOldestEntry() { return this.store.evictOldestEntry(); }

    public void clear() {
        this.store.clear();
        this.capture.clearPending(this == INSTANCE);
    }

    public void syncFrameAndEpoch(long frameSerial, int epoch) {
        if (this.cachedEpoch != epoch) {
            clear();
            this.cachedEpoch = epoch;
            this.lastFrameSerial = frameSerial;
            return;
        }
        if (this.lastFrameSerial != frameSerial) {
            this.capture.clearPending(this == INSTANCE);
            this.lastFrameSerial = frameSerial;
        }
    }

    // Runtime hooks (BlockEntityCullingMixin + ModelFeatureRendererGpuMixin)
    public boolean tryEmitOrPrepare(
        BlockEntity blockEntity, float partialTick,
        ModelFeatureRenderer.CrumblingOverlay crumblingOverlay,
        boolean hasOutline, Vec3 cameraPos, GpuEntityManager mgr
    ) {
        if (!Dx12Config.getInstance().isStaticBeCache() || !mgr.isInFrame()
                || cameraPos == null || crumblingOverlay != null || hasOutline) {
            if (blockEntity != null && (crumblingOverlay != null || hasOutline)) {
                invalidate(blockEntity.getBlockPos().asLong());
            }
            return false;
        }
        Level level = blockEntity.getLevel();
        if (level == null) return false;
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
        StaticBlockEntityEligibility.ResolvedMeta meta = this.capture.resolvedMeta;
        if (!StaticBlockEntityEligibility.resolveModelTypeAndLight(
                blockEntity, level, pos, state, partialTick, this.capture.scratchPos, meta)) {
            invalidate(posKey);
            return false;
        }
        CachedEntry hit = getMatching(posKey, state, meta.lightPacked, meta.xmasFlag, epoch);
        if (hit != null) {
            return mgr.emitPrebakedInstance(hit.records, hit.passes, hit.partCount,
                (float) (hit.wx - cameraPos.x), (float) (hit.wy - cameraPos.y), (float) (hit.wz - cameraPos.z));
        }
        this.capture.stagePendingPos(posKey, pos, state, meta.lightPacked, meta.xmasFlag,
            epoch, frameSerial, meta.modelTypeTag, cameraPos);
        return false;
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
}
