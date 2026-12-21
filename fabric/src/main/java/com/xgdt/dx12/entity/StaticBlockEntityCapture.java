package com.xgdt.dx12.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Pending capture correlation and part-record staging buffers for {@link StaticBlockEntityCache}.
 */
final class StaticBlockEntityCapture {
    private static final float POSE_MATCH_EPS = 1.0e-4f;

    private final StaticBlockEntityCache owner;
    private final Long2ObjectOpenHashMap<StaticBlockEntityEligibility.PendingCapture> pendingByPos =
        new Long2ObjectOpenHashMap<>(64);
    private final Long2ObjectOpenHashMap<StaticBlockEntityEligibility.PendingCapture> pendingByPose =
        new Long2ObjectOpenHashMap<>(64);
    private final Matrix4f scratchPose = new Matrix4f();
    final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
    final StaticBlockEntityEligibility.ResolvedMeta resolvedMeta =
        new StaticBlockEntityEligibility.ResolvedMeta();

    // Active capture scratch buffers (render thread only).
    private StaticBlockEntityEligibility.PendingCapture activeCapture;
    private byte[] captureBuf = new byte[16 * StaticBlockEntityCache.PART_BYTES];
    private int[] capturePasses = new int[16];
    private int capturePartCount;
    private boolean captureOverflow;

    StaticBlockEntityCapture(StaticBlockEntityCache owner) {
        this.owner = owner;
    }

    void clearPending(boolean isSingleton) {
        this.pendingByPos.clear();
        this.pendingByPose.clear();
        this.activeCapture = null;
        this.capturePartCount = 0;
        this.captureOverflow = false;
        if (isSingleton) {
            StaticBlockEntityCache.setFastPathFlags(false, false, false);
        }
    }

    void stagePendingPos(
            long posKey, BlockPos pos, BlockState state,
            int lightPacked, boolean xmasFlag, int epoch, long frameSerial,
            int modelTypeTag, Vec3 cameraPos) {
        if (this.pendingByPos.size() >= StaticBlockEntityCache.MAX_PENDING) {
            return;
        }
        StaticBlockEntityEligibility.PendingCapture pc = this.pendingByPos.get(posKey);
        if (pc == null) {
            pc = new StaticBlockEntityEligibility.PendingCapture();
            this.pendingByPos.put(posKey, pc);
            StaticBlockEntityCache.setHasPendingPosFlag(true);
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

    void onBlockEntitySubmit(
            BlockEntityRenderState state,
            PoseStack poseStack,
            Vec3 cameraPos,
            long lastFrameSerial,
            int cachedEpoch) {
        if (this.pendingByPos.isEmpty() || state.blockPos == null) {
            return;
        }
        StaticBlockEntityEligibility.PendingCapture pc = this.pendingByPos.remove(state.blockPos.asLong());
        if (this.pendingByPos.isEmpty()) {
            StaticBlockEntityCache.setHasPendingPosFlag(false);
        }
        if (pc == null || cameraPos == null
                || pc.frameSerial != lastFrameSerial
                || pc.epoch != cachedEpoch) {
            return;
        }
        // Keep the exact LightCoordsUtil lookup key; skip caching if the renderer submits a different light value.
        if (!StaticBlockEntityCache.canCommitLightKey(pc.lightPacked, state.lightCoords)) {
            return;
        }
        pc.camOx = (float) (pc.wx - cameraPos.x);
        pc.camOy = (float) (pc.wy - cameraPos.y);
        pc.camOz = (float) (pc.wz - cameraPos.z);

        if (!StaticBlockEntityEligibility.computeSubmitPose(pc, state, poseStack, this.scratchPose)) {
            return;
        }
        pc.poseTx = this.scratchPose.m30();
        pc.poseTy = this.scratchPose.m31();
        pc.poseTz = this.scratchPose.m32();
        long poseKey = StaticBlockEntityCache.packPoseKey(pc.poseTx, pc.poseTy, pc.poseTz);
        if (this.pendingByPose.containsKey(poseKey)) {
            return;
        }
        this.pendingByPose.put(poseKey, pc);
        StaticBlockEntityCache.setHasPendingPoseFlag(true);
    }

    boolean beginModelCapture(
            Matrix4fc submitPose,
            boolean isSingleton,
            long lastFrameSerial,
            int cachedEpoch) {
        if ((!StaticBlockEntityCache.hasPendingPose() && isSingleton)
                || submitPose == null || this.pendingByPose.isEmpty()) {
            return false;
        }
        float tx = submitPose.m30();
        float ty = submitPose.m31();
        float tz = submitPose.m32();
        long poseKey = StaticBlockEntityCache.packPoseKey(tx, ty, tz);
        StaticBlockEntityEligibility.PendingCapture pc = this.pendingByPose.get(poseKey);
        if (pc == null) {
            return false;
        }
        if (pc.frameSerial != lastFrameSerial || pc.epoch != cachedEpoch) {
            this.pendingByPose.remove(poseKey);
            if (this.pendingByPose.isEmpty() && isSingleton) {
                StaticBlockEntityCache.setHasPendingPoseFlag(false);
            }
            return false;
        }
        if (Math.abs(pc.poseTx - tx) > POSE_MATCH_EPS
                || Math.abs(pc.poseTy - ty) > POSE_MATCH_EPS
                || Math.abs(pc.poseTz - tz) > POSE_MATCH_EPS) {
            return false;
        }
        this.pendingByPose.remove(poseKey);
        if (this.pendingByPose.isEmpty() && isSingleton) {
            StaticBlockEntityCache.setHasPendingPoseFlag(false);
        }
        this.activeCapture = pc;
        this.capturePartCount = 0;
        this.captureOverflow = false;
        if (isSingleton) {
            StaticBlockEntityCache.setCapturingFlag(true);
        }
        return true;
    }

    void recordCapturedPart(ByteBuffer src, int srcOffset, int pass) {
        if (this.captureOverflow || this.activeCapture == null) {
            return;
        }
        int idx = this.capturePartCount;
        if (idx >= StaticBlockEntityCache.MAX_PARTS_PER_BE) {
            this.captureOverflow = true;
            return;
        }
        if (idx >= this.capturePasses.length) {
            int newCap = Math.min(StaticBlockEntityCache.MAX_PARTS_PER_BE, this.capturePasses.length * 2);
            this.capturePasses = Arrays.copyOf(this.capturePasses, newCap);
            this.captureBuf = Arrays.copyOf(this.captureBuf, newCap * StaticBlockEntityCache.PART_BYTES);
        }
        int dstOff = idx * StaticBlockEntityCache.PART_BYTES;
        src.get(srcOffset, this.captureBuf, dstOff, StaticBlockEntityCache.PART_BYTES);
        this.capturePasses[idx] = pass;
        this.capturePartCount = idx + 1;
    }

    void finishModelCapture(
            boolean success,
            boolean isSingleton,
            long lastFrameSerial,
            int cachedEpoch) {
        StaticBlockEntityEligibility.PendingCapture pc = this.activeCapture;
        int count = this.capturePartCount;
        boolean overflow = this.captureOverflow;
        this.activeCapture = null;
        this.capturePartCount = 0;
        this.captureOverflow = false;
        if (isSingleton) {
            StaticBlockEntityCache.setCapturingFlag(false);
        }

        if (!success || overflow || pc == null || count <= 0
                || count > StaticBlockEntityCache.MAX_PARTS_PER_BE
                || pc.frameSerial != lastFrameSerial || pc.epoch != cachedEpoch) {
            return;
        }
        this.owner.ensureCapacityFor(pc.posKey);
        byte[] records = Arrays.copyOf(this.captureBuf, count * StaticBlockEntityCache.PART_BYTES);
        int[] passes = Arrays.copyOf(this.capturePasses, count);
        StaticBlockEntityCache.subtractOrigin(records, count, pc.camOx, pc.camOy, pc.camOz);
        this.owner.put(pc.posKey, pc.wx, pc.wy, pc.wz, pc.blockState,
            pc.lightPacked, pc.xmasFlag, pc.epoch, records, passes, count);
    }

    void stagePendingPoseForTest(
            long posKey, int wx, int wy, int wz, Object state,
            int lightPacked, boolean xmasFlag, int epoch, long frameSerial,
            int modelTypeTag, float tx, float ty, float tz) {
        StaticBlockEntityEligibility.PendingCapture pc = new StaticBlockEntityEligibility.PendingCapture();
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
        long poseKey = StaticBlockEntityCache.packPoseKey(tx, ty, tz);
        this.pendingByPose.put(poseKey, pc);
    }
}
