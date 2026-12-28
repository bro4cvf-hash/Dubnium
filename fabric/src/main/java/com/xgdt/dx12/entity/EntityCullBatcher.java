package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.Dx12GpuEntitiesNative;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure batch packer for the native C++ entity AABB + distance + frustum cull kernel (Wave 3).
 * Ready for A/B testing via {@code -Ddx12.nativeEntityCull=true} before hooking into
 * {@code EntityRenderDispatcher}.
 */
public final class EntityCullBatcher {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.nativeEntityCull", "false"));

    public static final int INPUT_BYTES = 32;
    public static final int FRUSTUM_PLANES_BYTES = 96;
    private static final int INITIAL_CAP = 1024;

    private ByteBuffer inputs;
    private ByteBuffer outVisible;
    private final ByteBuffer frustumPlanes =
        ByteBuffer.allocateDirect(FRUSTUM_PLANES_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private int count;
    private int visibleCount;

    private void ensureBuffers(int neededCount) {
        if (this.inputs == null) {
            int cap = Math.max(INITIAL_CAP, neededCount);
            this.inputs = ByteBuffer.allocateDirect(cap * INPUT_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            this.outVisible = ByteBuffer.allocateDirect(cap).order(ByteOrder.LITTLE_ENDIAN);
            return;
        }
        int curCap = this.outVisible.capacity();
        if (neededCount > curCap) {
            int newCap = curCap;
            while (newCap < neededCount) {
                newCap *= 2;
            }
            ByteBuffer grown = ByteBuffer.allocateDirect(newCap * INPUT_BYTES).order(ByteOrder.LITTLE_ENDIAN);
            this.inputs.flip();
            grown.put(this.inputs);
            this.inputs = grown;
            this.outVisible = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    public void reset() {
        this.count = 0;
        this.visibleCount = 0;
        if (this.inputs != null) {
            this.inputs.clear();
        }
        if (this.outVisible != null) {
            this.outVisible.clear();
        }
        this.frustumPlanes.clear();
    }

    /** Writes one inward-pointing camera-relative frustum plane ({@code index} in {@code 0..5}). */
    public void setFrustumPlane(int index, float nx, float ny, float nz, float d) {
        if (index < 0 || index >= 6) {
            return;
        }
        int off = index * 16;
        this.frustumPlanes.putFloat(off, nx);
        this.frustumPlanes.putFloat(off + 4, ny);
        this.frustumPlanes.putFloat(off + 8, nz);
        this.frustumPlanes.putFloat(off + 12, d);
    }

    /** Appends one 32-byte {@code EntityCullInput} record and returns its index. */
    public int addEntity(float minX, float minY, float minZ,
                         float maxX, float maxY, float maxZ, float viewDistScale) {
        int idx = this.count;
        ensureBuffers(idx + 1);
        this.inputs.putFloat(minX).putFloat(minY).putFloat(minZ);
        this.inputs.putFloat(maxX).putFloat(maxY).putFloat(maxZ);
        this.inputs.putFloat(viewDistScale).putFloat(0.0f);
        this.count = idx + 1;
        return idx;
    }

    /** Runs the native batch cull kernel. Returns visible count, or {@code -1} on error. */
    public int cull(double camX, double camY, double camZ, float inflate, float renderDistBlocks) {
        if (this.count <= 0) {
            this.visibleCount = 0;
            return 0;
        }
        int vis = Dx12GpuEntitiesNative.cullEntitiesBatch(
            this.inputs, 0, this.count, camX, camY, camZ,
            this.frustumPlanes, 0, inflate, renderDistBlocks,
            this.outVisible, 0);
        this.visibleCount = Math.max(0, vis);
        return vis;
    }

    public boolean isVisible(int index) {
        return index >= 0 && index < this.count && this.outVisible != null
            && this.outVisible.get(index) != 0;
    }

    public int getCount() {
        return this.count;
    }

    public int getVisibleCount() {
        return this.visibleCount;
    }
}
