package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.Dx12GpuEntitiesNative;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.model.geom.ModelPart;
import org.joml.Matrix4fc;

/**
 * Batches flat 96-byte {@code GpuPartPoseCmd} records per pass for native C++ hierarchy
 * pose evaluation (Wave 2). Zero {@code sin}/{@code cos} or matrix multiplies run in Java.
 */
public final class GpuEntityPoseBatcher {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.nativeEntityPoseEval", "false"));
    public static final boolean USE_TRIG_CACHE =
        Boolean.parseBoolean(System.getProperty("dx12.nativeEntityPoseCache", "false"));

    public static final int ROOT_MAT_BYTES = 12 * 4;
    public static final int POSE_CMD_BYTES = 96;
    public static final int POSE_FLAG_SKIP_DRAW = 1 << 31;
    private static final int MAX_STACK_DEPTH = 16;
    private static final int INITIAL_ROOT_CAP = 1024;
    private static final int INITIAL_CMD_CAP = 4096;

    private final ByteBuffer[] rootMats = new ByteBuffer[GpuEntityManager.PASS_COUNT];
    private final ByteBuffer[] poseCmds = new ByteBuffer[GpuEntityManager.PASS_COUNT];
    private final int[] rootCounts = new int[GpuEntityManager.PASS_COUNT];
    private final int[] cmdCounts = new int[GpuEntityManager.PASS_COUNT];

    private void ensureBuffers(int pass) {
        if (this.rootMats[pass] == null) {
            this.rootMats[pass] = ByteBuffer.allocateDirect(INITIAL_ROOT_CAP * ROOT_MAT_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        }
        if (this.poseCmds[pass] == null) {
            this.poseCmds[pass] = ByteBuffer.allocateDirect(INITIAL_CMD_CAP * POSE_CMD_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    private ByteBuffer growBuffer(ByteBuffer old, int neededBytes) {
        int newCap = old.capacity();
        while (newCap < neededBytes) {
            newCap *= 2;
        }
        ByteBuffer grown = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
        old.flip();
        grown.put(old);
        return grown;
    }

    private void ensureRootSpace(int pass) {
        ByteBuffer buf = this.rootMats[pass];
        if (buf.remaining() < ROOT_MAT_BYTES) {
            this.rootMats[pass] = growBuffer(buf, buf.position() + ROOT_MAT_BYTES);
        }
    }

    private void ensureCmdSpace(int pass) {
        ByteBuffer buf = this.poseCmds[pass];
        if (buf.remaining() < POSE_CMD_BYTES) {
            this.poseCmds[pass] = growBuffer(buf, buf.position() + POSE_CMD_BYTES);
        }
    }

    /**
     * Captures a {@link ModelPart} tree into flat topological pose commands for {@code pass}.
     * Returns the number of commands emitted (including skip-draw parent transforms), or {@code -1} on failure.
     */
    public int captureModel(GpuEntityGeometryCache cache, ModelPart root, Matrix4fc pose, int pass,
                            int tintedColor, int lightOverlay, int skinSlot, int flags,
                            float u0, float v0, float u1, float v1, int depthBiasBucket) {
        if (!ENABLED || root == null || !root.visible || pose == null
                || pass < 0 || pass >= GpuEntityManager.PASS_COUNT) {
            return 0;
        }
        ensureBuffers(pass);
        int savedRootCount = this.rootCounts[pass];
        int savedRootPos = this.rootMats[pass].position();
        int savedCmdCount = this.cmdCounts[pass];
        int savedCmdPos = this.poseCmds[pass].position();

        ensureRootSpace(pass);
        int rootIdx = this.rootCounts[pass];
        ByteBuffer rBuf = this.rootMats[pass];
        rBuf.putFloat(pose.m00()).putFloat(pose.m10()).putFloat(pose.m20()).putFloat(pose.m30());
        rBuf.putFloat(pose.m01()).putFloat(pose.m11()).putFloat(pose.m21()).putFloat(pose.m31());
        rBuf.putFloat(pose.m02()).putFloat(pose.m12()).putFloat(pose.m22()).putFloat(pose.m32());
        this.rootCounts[pass] = rootIdx + 1;

        int rc = writeSubtree(cache, root, -1, rootIdx, 0, pass,
            tintedColor, lightOverlay, skinSlot, flags, u0, v0, u1, v1, depthBiasBucket);
        if (rc <= 0) {
            this.rootCounts[pass] = savedRootCount;
            this.rootMats[pass].position(savedRootPos);
            this.cmdCounts[pass] = savedCmdCount;
            this.poseCmds[pass].position(savedCmdPos);
            return rc;
        }
        return rc;
    }

    private int writeSubtree(GpuEntityGeometryCache cache, ModelPart part,
                             int parentIdx, int rootIdx, int depth, int pass,
                             int tintedColor, int lightOverlay, int skinSlot, int flags,
                             float u0, float v0, float u1, float v1, int depthBiasBucket) {
        if (!part.visible || depth + 1 >= MAX_STACK_DEPTH) {
            return 0;
        }
        GpuEntityGeometryCache.BakedPart baked = cache.getOrBake(part);
        if (baked == null) {
            return -1;
        }
        if (!baked.hasGeometry && baked.children.length == 0) {
            return 0;
        }

        ensureCmdSpace(pass);
        int myIdx = this.cmdCounts[pass];
        ByteBuffer cBuf = this.poseCmds[pass];
        int emitFlags = (part.skipDraw || !baked.hasGeometry) ? (flags | POSE_FLAG_SKIP_DRAW) : flags;

        cBuf.putInt(parentIdx);
        cBuf.putInt(rootIdx);
        cBuf.putFloat(part.x).putFloat(part.y).putFloat(part.z);
        cBuf.putFloat(part.xRot).putFloat(part.yRot).putFloat(part.zRot);
        cBuf.putFloat(part.xScale).putFloat(part.yScale).putFloat(part.zScale);
        cBuf.putInt(tintedColor);
        cBuf.putInt(lightOverlay);
        cBuf.putInt(skinSlot);
        cBuf.putInt(emitFlags);
        cBuf.putInt(baked.baseIndex);
        cBuf.putInt(baked.indexCount);
        cBuf.putInt(baked.baseVertex);
        cBuf.putFloat(u0).putFloat(v0).putFloat(u1).putFloat(v1);
        cBuf.putInt(depthBiasBucket);
        cBuf.putInt(0);
        this.cmdCounts[pass] = myIdx + 1;

        int emitted = 1;
        ModelPart[] children = baked.children;
        for (int i = 0; i < children.length; i++) {
            int sub = writeSubtree(cache, children[i], myIdx, rootIdx, depth + 1, pass,
                tintedColor, lightOverlay, skinSlot, flags, u0, v0, u1, v1, depthBiasBucket);
            if (sub < 0) {
                return -1;
            }
            emitted += sub;
        }
        return emitted;
    }

    /** Evaluates and renders all pending pose commands for {@code pass} in a single JNI call. */
    public int flushPass(long cmdCtx, int pass, long lightmapViewHandle,
                         boolean hasDepth, boolean flipY, int width, int height) {
        if (pass < 0 || pass >= GpuEntityManager.PASS_COUNT) {
            return 0;
        }
        int rCount = this.rootCounts[pass];
        int cCount = this.cmdCounts[pass];
        if (cCount <= 0) {
            return 0;
        }
        this.rootCounts[pass] = 0;
        this.cmdCounts[pass] = 0;
        ByteBuffer rBuf = this.rootMats[pass];
        ByteBuffer cBuf = this.poseCmds[pass];
        int drawn = Dx12GpuEntitiesNative.renderPoseBatch(
            cmdCtx, pass, rBuf, 0, rCount, cBuf, 0, cCount,
            lightmapViewHandle, hasDepth, flipY, width, height, USE_TRIG_CACHE);
        rBuf.clear();
        cBuf.clear();
        return drawn;
    }

    public boolean hasPending(int pass) {
        return pass >= 0 && pass < GpuEntityManager.PASS_COUNT && this.cmdCounts[pass] > 0;
    }

    public int getPendingCmdCount(int pass) {
        return (pass >= 0 && pass < GpuEntityManager.PASS_COUNT) ? this.cmdCounts[pass] : 0;
    }

    public void rollback(int pass, int savedRootCount, int savedCmdCount) {
        if (pass < 0 || pass >= GpuEntityManager.PASS_COUNT) {
            return;
        }
        if (savedRootCount >= 0 && savedRootCount < this.rootCounts[pass] && this.rootMats[pass] != null) {
            this.rootCounts[pass] = savedRootCount;
            this.rootMats[pass].position(savedRootCount * ROOT_MAT_BYTES);
        }
        if (savedCmdCount >= 0 && savedCmdCount < this.cmdCounts[pass] && this.poseCmds[pass] != null) {
            this.cmdCounts[pass] = savedCmdCount;
            this.poseCmds[pass].position(savedCmdCount * POSE_CMD_BYTES);
        }
    }

    public void reset() {
        for (int p = 0; p < GpuEntityManager.PASS_COUNT; p++) {
            this.rootCounts[p] = 0;
            this.cmdCounts[p] = 0;
            if (this.rootMats[p] != null) {
                this.rootMats[p].clear();
            }
            if (this.poseCmds[p] != null) {
                this.poseCmds[p].clear();
            }
        }
    }
}
