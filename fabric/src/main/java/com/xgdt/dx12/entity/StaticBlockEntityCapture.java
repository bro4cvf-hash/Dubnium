package com.xgdt.dx12.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.util.ArrayList;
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
        new Long2ObjectOpenHashMap<>(256);
    private final Long2ObjectOpenHashMap<StaticBlockEntityEligibility.PendingCapture> pendingByPose =
        new Long2ObjectOpenHashMap<>(256);
    private final ArrayList<StaticBlockEntityEligibility.PendingCapture> pool = new ArrayList<>(128);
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

    private StaticBlockEntityEligibility.PendingCapture borrow() {
        int sz = this.pool.size();
        return sz > 0 ? this.pool.remove(sz - 1) : new StaticBlockEntityEligibility.PendingCapture();
    }

    private void recycle(StaticBlockEntityEligibility.PendingCapture pc) {
        if (pc == null) return;
        pc.blockState = null;
        pc.neighborChest = null;
        pc.neighborState = null;
        pc.blockEntity = null;
        if (this.pool.size() < StaticBlockEntityCache.MAX_PENDING) {
            this.pool.add(pc);
        }
    }

    void clearPending(boolean isSingleton) {
        if (!this.pendingByPos.isEmpty()) {
            for (StaticBlockEntityEligibility.PendingCapture pc : this.pendingByPos.values()) recycle(pc);
            this.pendingByPos.clear();
        }
        if (!this.pendingByPose.isEmpty()) {
            for (StaticBlockEntityEligibility.PendingCapture pc : this.pendingByPose.values()) recycle(pc);
            this.pendingByPose.clear();
        }
        if (this.activeCapture != null) {
            recycle(this.activeCapture);
            this.activeCapture = null;
        }
        this.capturePartCount = 0;
        this.captureOverflow = false;
        if (isSingleton) {
            StaticBlockEntityCache.setFastPathFlags(false, false, false);
        }
    }

    void stagePendingPos(
            Object blockEntity, long posKey, BlockPos pos, BlockState state,
            StaticBlockEntityEligibility.ResolvedMeta meta,
            int epoch, long frameSerial, Vec3 cameraPos) {
        if (this.pendingByPos.size() >= StaticBlockEntityCache.MAX_PENDING) {
            return;
        }
        StaticBlockEntityEligibility.PendingCapture pc = this.pendingByPos.get(posKey);
        if (pc == null) {
            pc = borrow();
            this.pendingByPos.put(posKey, pc);
            StaticBlockEntityCache.setHasPendingPosFlag(true);
        }
        pc.posKey = posKey;
        pc.wx = pos.getX();
        pc.wy = pos.getY();
        pc.wz = pos.getZ();
        pc.blockState = state;
        pc.lightPacked = meta.lightPacked;
        pc.xmasFlag = meta.xmasFlag;
        pc.epoch = epoch;
        pc.frameSerial = frameSerial;
        pc.modelTypeTag = meta.modelTypeTag;
        pc.neighborChest = meta.neighborChest;
        pc.neighborState = meta.neighborState;
        pc.selfSectionKey = meta.selfSectionKey;
        pc.neighborSectionKey = meta.neighborSectionKey;
        pc.selfLightGen = meta.selfLightGen;
        pc.neighborLightGen = meta.neighborLightGen;
        pc.blockEntity = blockEntity;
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
            recycle(pc);
            return;
        }
        // Keep the exact LightCoordsUtil lookup key; skip caching if the renderer submits a different light value.
        if (!StaticBlockEntityCache.canCommitLightKey(pc.lightPacked, state.lightCoords)) {
            recycle(pc);
            return;
        }
        pc.camOx = (float) (pc.wx - cameraPos.x);
        pc.camOy = (float) (pc.wy - cameraPos.y);
        pc.camOz = (float) (pc.wz - cameraPos.z);

        if (!StaticBlockEntityEligibility.computeSubmitPose(pc, state, poseStack, this.scratchPose)) {
            recycle(pc);
            return;
        }
        pc.poseTx = this.scratchPose.m30();
        pc.poseTy = this.scratchPose.m31();
        pc.poseTz = this.scratchPose.m32();
        pc.poseM00 = this.scratchPose.m00();
        pc.poseM02 = this.scratchPose.m02();
        pc.poseM20 = this.scratchPose.m20();
        pc.poseM22 = this.scratchPose.m22();
        long poseKey = StaticBlockEntityCache.packPoseKey(
            pc.poseTx, pc.poseTy, pc.poseTz, pc.poseM00, pc.poseM02, pc.poseM20, pc.poseM22);
        if (this.pendingByPose.containsKey(poseKey)) {
            recycle(pc);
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
        float tx = submitPose.m30(), ty = submitPose.m31(), tz = submitPose.m32();
        float m00 = submitPose.m00(), m02 = submitPose.m02(), m20 = submitPose.m20(), m22 = submitPose.m22();
        long poseKey = StaticBlockEntityCache.packPoseKey(tx, ty, tz, m00, m02, m20, m22);
        StaticBlockEntityEligibility.PendingCapture pc = this.pendingByPose.get(poseKey);
        if (pc == null) {
            return false;
        }
        if (pc.frameSerial != lastFrameSerial || pc.epoch != cachedEpoch) {
            this.pendingByPose.remove(poseKey);
            recycle(pc);
            if (this.pendingByPose.isEmpty() && isSingleton) {
                StaticBlockEntityCache.setHasPendingPoseFlag(false);
            }
            return false;
        }
        if (Math.abs(pc.poseTx - tx) > POSE_MATCH_EPS
                || Math.abs(pc.poseTy - ty) > POSE_MATCH_EPS
                || Math.abs(pc.poseTz - tz) > POSE_MATCH_EPS
                || Math.abs(pc.poseM00 - m00) > POSE_MATCH_EPS
                || Math.abs(pc.poseM02 - m02) > POSE_MATCH_EPS
                || Math.abs(pc.poseM20 - m20) > POSE_MATCH_EPS
                || Math.abs(pc.poseM22 - m22) > POSE_MATCH_EPS) {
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
            recycle(pc);
            return;
        }
        this.owner.ensureCapacityFor(pc.posKey);
        byte[] records = Arrays.copyOf(this.captureBuf, count * StaticBlockEntityCache.PART_BYTES);
        int[] passes = Arrays.copyOf(this.capturePasses, count);
        if (pc.modelTypeTag == StaticBlockEntityCache.TAG_CHEST
                || pc.modelTypeTag == StaticBlockEntityCache.TAG_SHULKER) {
            Arrays.fill(passes, GpuEntityManager.PASS_SOLID);
        }
        if (pc.modelTypeTag == StaticBlockEntityCache.TAG_SHULKER && count == 2) {
            // Closed ShulkerModel adds lid (part 0) then base (part 1) with coplanar sides (zero dilation).
            // Push lid back by 16 bias buckets (3.2e-5, ~268 ULPs) so base cleanly wins ties across all angles.
            records[StaticBlockEntityCache.PART_BYTES - 4] = 16;
            records[StaticBlockEntityCache.PART_BYTES - 3] = 0;
            records[StaticBlockEntityCache.PART_BYTES - 2] = 0;
            records[StaticBlockEntityCache.PART_BYTES - 1] = 0;
        }
        StaticBlockEntityCache.subtractOrigin(records, count, pc.camOx, pc.camOy, pc.camOz);
        if (pc.wx >= 110 && pc.wx <= 130 && pc.wy == 140 && pc.wz == 165) {
            StringBuilder sb = new StringBuilder();
            sb.append("capture ").append(pc.wx).append(',').append(pc.wy).append(',').append(pc.wz)
              .append(" tag=").append(pc.modelTypeTag).append(" count=").append(count)
              .append(" passes=").append(Arrays.toString(passes)).append('\n');
            java.nio.ByteBuffer db = java.nio.ByteBuffer.wrap(records).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count; i++) {
                int b = i * StaticBlockEntityCache.PART_BYTES;
                sb.append("  p").append(i).append(" m=");
                for (int k = 0; k < 12; k++) {
                    sb.append(StaticBlockEntityCache.getFloatLE(records, b + k * 4));
                    if (k != 11) sb.append(',');
                }
                sb.append(" tint=").append(db.getInt(b + 48))
                  .append(" light=").append(db.getInt(b + 52))
                  .append(" skin=").append(db.getInt(b + 56))
                  .append(" flags=").append(db.getInt(b + 60))
                  .append(" bi=").append(db.getInt(b + 64))
                  .append(" ic=").append(db.getInt(b + 68))
                  .append(" bv=").append(db.getInt(b + 72))
                  .append(" uv=").append(StaticBlockEntityCache.getFloatLE(records, b + 76)).append(',')
                  .append(StaticBlockEntityCache.getFloatLE(records, b + 80)).append(',')
                  .append(StaticBlockEntityCache.getFloatLE(records, b + 84)).append(',')
                  .append(StaticBlockEntityCache.getFloatLE(records, b + 88))
                  .append(" bias=").append(db.getInt(b + 92)).append('\n');
            }
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of("E:/Minecraft/perfomance/DirectXmod/fabric/run/geom_debug.txt"), sb.toString(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
            } catch (Throwable ignored) {}
        }
        StaticBlockEntityCache.CachedEntry entry = this.owner.putFromCapture(pc, records, passes, count);
        if (entry != null && pc.blockEntity instanceof StaticBlockEntityCache.EntryHolder holder) {
            holder.dx12$setStaticBeEntry(entry);
        }
        recycle(pc);
    }

    void stagePendingPoseForTest(
            long posKey, int wx, int wy, int wz, Object state,
            int lightPacked, boolean xmasFlag, int epoch, long frameSerial,
            int modelTypeTag, float tx, float ty, float tz) {
        stagePendingPoseWithBasisForTest(posKey, wx, wy, wz, state, lightPacked, xmasFlag,
            epoch, frameSerial, modelTypeTag, tx, ty, tz, 1.0f, 0.0f, 0.0f, 1.0f);
    }

    void stagePendingPoseWithBasisForTest(
            long posKey, int wx, int wy, int wz, Object state,
            int lightPacked, boolean xmasFlag, int epoch, long frameSerial,
            int modelTypeTag, float tx, float ty, float tz,
            float m00, float m02, float m20, float m22) {
        StaticBlockEntityEligibility.PendingCapture pc = borrow();
        pc.posKey = posKey; pc.wx = wx; pc.wy = wy; pc.wz = wz;
        pc.blockState = state; pc.lightPacked = lightPacked; pc.xmasFlag = xmasFlag;
        pc.epoch = epoch; pc.frameSerial = frameSerial; pc.modelTypeTag = modelTypeTag;
        pc.poseTx = tx; pc.poseTy = ty; pc.poseTz = tz;
        pc.poseM00 = m00; pc.poseM02 = m02; pc.poseM20 = m20; pc.poseM22 = m22;
        this.pendingByPose.put(StaticBlockEntityCache.packPoseKey(tx, ty, tz, m00, m02, m20, m22), pc);
    }
}
