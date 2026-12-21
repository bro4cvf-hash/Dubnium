package com.xgdt.dx12.dx12;

import java.lang.foreign.MemorySegment;

/**
 * Backing implementation for {@link Dx12Scene.DirtyInstanceTable}.
 *
 * <p>Each slot tracks a monotonically increasing epoch on mutation and a per-frame-slot
 * synced epoch across all {@link Dx12Scene#FRAME_SLOTS} ring buffers. When a slot has not changed
 * since a frame slot last absorbed it, flushing writes <b>0 bytes</b> for that slot.
 */
final class SceneDirtyInstanceTable {
    private final int capacity;
    private final boolean[] occupied;
    private final int[] freeStack;
    private int freeTop;
    private int activeCount;

    // Per-slot packed primitive state (zero per-instance object allocation).
    private final float[] mat12;   // 12 floats per slot
    private final float[] color4;  // 4 floats per slot
    private final float[] uv4;     // 4 floats per slot
    private final int[] meta4;     // 4 ints per slot (meshId, flags, light, texSlot)

    // Epoch tracking for multi-buffered ring synchronization.
    private final int[] slotEpoch;
    private final int[][] syncedEpoch; // [FRAME_SLOTS][capacity]
    private int globalEpoch = 1;

    SceneDirtyInstanceTable(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be > 0");
        }
        this.capacity = capacity;
        this.occupied = new boolean[capacity];
        this.freeStack = new int[capacity];
        this.freeTop = capacity;
        for (int i = 0; i < capacity; i++) {
            this.freeStack[i] = capacity - 1 - i;
        }
        this.mat12 = new float[capacity * 12];
        this.color4 = new float[capacity * 4];
        this.uv4 = new float[capacity * 4];
        this.meta4 = new int[capacity * 4];
        this.slotEpoch = new int[capacity];
        this.syncedEpoch = new int[Dx12Scene.FRAME_SLOTS][capacity];
    }

    int capacity() {
        return capacity;
    }

    int activeCount() {
        return activeCount;
    }

    /** Allocates a free instance slot index, or returns {@code -1} if full. */
    int allocate() {
        if (freeTop == 0) {
            return -1;
        }
        int id = freeStack[--freeTop];
        occupied[id] = true;
        activeCount++;
        slotEpoch[id] = ++globalEpoch;
        return id;
    }

    /** Frees a previously allocated slot. */
    void free(int id) {
        if (id < 0 || id >= capacity || !occupied[id]) {
            return;
        }
        occupied[id] = false;
        activeCount--;
        freeStack[freeTop++] = id;
        slotEpoch[id] = 0;
        for (int s = 0; s < Dx12Scene.FRAME_SLOTS; s++) {
            syncedEpoch[s][id] = 0;
        }
    }

    /** Returns the current mutation epoch for {@code id}. */
    int getEpoch(int id) {
        return slotEpoch[id];
    }

    /** Returns {@code true} if {@code id} has un-flushed changes for {@code frameSlot}. */
    boolean isDirtyForSlot(int id, int frameSlot) {
        return occupied[id] && slotEpoch[id] != syncedEpoch[frameSlot][id];
    }

    /**
     * Updates slot state using raw bit comparison. Does NOT advance the slot epoch
     * or trigger any GPU upload write if all fields are identical to the retained state.
     *
     * @return {@code true} if any field changed and the slot was marked dirty
     */
    boolean update(
            int id,
            float[] m12,
            float r,
            float g,
            float b,
            float a,
            float u0,
            float v0,
            float u1,
            float v1,
            int meshId,
            int flags,
            int light,
            int texSlot) {
        if (id < 0 || id >= capacity || !occupied[id]) {
            return false;
        }
        boolean changed = false;
        int mBase = id * 12;
        for (int i = 0; i < 12; i++) {
            float nv = m12[i];
            if (Float.floatToRawIntBits(mat12[mBase + i]) != Float.floatToRawIntBits(nv)) {
                mat12[mBase + i] = nv;
                changed = true;
            }
        }
        int cBase = id << 2;
        if (Float.floatToRawIntBits(color4[cBase]) != Float.floatToRawIntBits(r)) {
            color4[cBase] = r;
            changed = true;
        }
        if (Float.floatToRawIntBits(color4[cBase + 1]) != Float.floatToRawIntBits(g)) {
            color4[cBase + 1] = g;
            changed = true;
        }
        if (Float.floatToRawIntBits(color4[cBase + 2]) != Float.floatToRawIntBits(b)) {
            color4[cBase + 2] = b;
            changed = true;
        }
        if (Float.floatToRawIntBits(color4[cBase + 3]) != Float.floatToRawIntBits(a)) {
            color4[cBase + 3] = a;
            changed = true;
        }
        if (Float.floatToRawIntBits(uv4[cBase]) != Float.floatToRawIntBits(u0)) {
            uv4[cBase] = u0;
            changed = true;
        }
        if (Float.floatToRawIntBits(uv4[cBase + 1]) != Float.floatToRawIntBits(v0)) {
            uv4[cBase + 1] = v0;
            changed = true;
        }
        if (Float.floatToRawIntBits(uv4[cBase + 2]) != Float.floatToRawIntBits(u1)) {
            uv4[cBase + 2] = u1;
            changed = true;
        }
        if (Float.floatToRawIntBits(uv4[cBase + 3]) != Float.floatToRawIntBits(v1)) {
            uv4[cBase + 3] = v1;
            changed = true;
        }
        if (meta4[cBase] != meshId) {
            meta4[cBase] = meshId;
            changed = true;
        }
        if (meta4[cBase + 1] != flags) {
            meta4[cBase + 1] = flags;
            changed = true;
        }
        if (meta4[cBase + 2] != light) {
            meta4[cBase + 2] = light;
            changed = true;
        }
        if (meta4[cBase + 3] != texSlot) {
            meta4[cBase + 3] = texSlot;
            changed = true;
        }
        if (changed) {
            slotEpoch[id] = ++globalEpoch;
        }
        return changed;
    }

    /**
     * Writes ONLY slots whose epoch differs from {@code frameSlot}'s synced epoch into
     * {@code scene}'s dynamic ring starting at {@code poolBaseByteOffset}.
     *
     * @return number of instance slots actually written (0 when all slots are clean)
     */
    int flushDirtyToSlot(Dx12Scene scene, int frameSlot, int poolBaseByteOffset) {
        Dx12Scene.validateFrameSlot(frameSlot);
        MemorySegment ring = scene.requireDynamicRing();
        long slotBase = (long) frameSlot * (long) scene.getDynamicSlotBytes()
                + Integer.toUnsignedLong(poolBaseByteOffset);
        int[] synced = syncedEpoch[frameSlot];
        int written = 0;

        for (int id = 0; id < capacity; id++) {
            if (!occupied[id]) {
                continue;
            }
            int epoch = slotEpoch[id];
            if (epoch == synced[id]) {
                continue;
            }
            int mBase = id * 12;
            int cBase = id << 2;
            long dstOff = slotBase + (long) id * Dx12Scene.INSTANCE_SLOT_BYTES;
            SceneSegmentWriter.writeInstanceAt(
                    ring,
                    dstOff,
                    mat12,
                    mBase,
                    color4[cBase],
                    color4[cBase + 1],
                    color4[cBase + 2],
                    color4[cBase + 3],
                    uv4[cBase],
                    uv4[cBase + 1],
                    uv4[cBase + 2],
                    uv4[cBase + 3],
                    meta4[cBase],
                    meta4[cBase + 1],
                    meta4[cBase + 2],
                    meta4[cBase + 3]);
            synced[id] = epoch;
            written++;
        }
        return written;
    }
}
