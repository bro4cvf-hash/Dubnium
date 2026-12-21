package com.xgdt.dx12.dx12;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Zero-copy Java 25 {@link MemorySegment} adapter over the native {@code Dx12Scene}
 * dynamic ring buffer and static terrain upload slab.
 *
 * <p>All pod writers use unaligned little-endian {@link ValueLayout} stores so
 * chunk/entity/UI producers write directly into persistently mapped GPU upload
 * memory with zero intermediate heap allocations or JNI byte copies.
 */
public final class Dx12Scene {
    /** Number of in-flight frame slots matching native {@code kCommandRingSize = 4}. */
    public static final int FRAME_SLOTS = 4;

    /** Fixed byte size of one native {@code SceneCmd} entry. */
    public static final int SCENE_CMD_BYTES = 32;

    /** Fixed byte size of one native {@code InstanceData} slot (mat12 + rgba + uv4 + meta4). */
    public static final int INSTANCE_SLOT_BYTES = 96;

    /** Fixed byte size of one {@code SectionOp} (16B header + 176B {@code GpuSectionDesc}). */
    public static final int SECTION_OP_BYTES = 192;

    /** Fixed byte size of the embedded {@code GpuSectionDesc} inside a {@code SectionOp}. */
    public static final int SECTION_DESC_BYTES = 176;

    /** Fixed byte size of one {@code CopyOp} ({@code uint64 srcOffset, dstOffset, sizeBytes}). */
    public static final int COPY_OP_BYTES = 24;

    // SceneCmd opcodes (1..10) matching native dx12_scene.h (kCmd*).
    public static final int CMD_CLEAR = 1;
    public static final int CMD_TERRAIN_OPAQUE = 2;
    public static final int CMD_TERRAIN_TRANSLUCENT = 3;
    public static final int CMD_INSTANCES_SOLID = 4;
    public static final int CMD_INSTANCES_TRANSLUCENT = 5;
    public static final int CMD_PARTICLES_COMPUTE = 6;
    public static final int CMD_ANIM_TEX_COMPUTE = 7;
    public static final int CMD_UI_QUAD_BATCH = 8;
    public static final int CMD_BARRIER_FLUSH = 9;
    public static final int CMD_WEATHER_BATCH = 10;

    // Unaligned little-endian ValueLayouts for zero-overhead MemorySegment writes.
    private static final ValueLayout.OfInt LE_INT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat LE_FLOAT =
            ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LE_LONG =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private MemorySegment dynamicRing;
    private int dynamicSlotBytes;
    private MemorySegment staticSlab;
    private int staticSlabSlotBytes;
    private boolean nativeAttached;

    /** Creates an unattached {@code Dx12Scene}. Call {@link #initNative} or {@link #attachSegments}. */
    public Dx12Scene() {}

    /**
     * Initializes the native {@code Dx12Scene} backend and wraps the persistently mapped
     * dynamic ring and static upload slab via {@link MemorySegment#ofBuffer(ByteBuffer)}.
     */
    public boolean initNative(int maxArenaVerts, int maxSections, int maxInstances, boolean use20ByteVerts) {
        if (!Dx12SceneNative.isLoaded()) {
            return false;
        }
        if (!Dx12SceneNative.init(maxArenaVerts, maxSections, maxInstances, use20ByteVerts)) {
            return false;
        }
        ByteBuffer dynBuf = Dx12SceneNative.mapDynamicRing();
        ByteBuffer staticBuf = Dx12SceneNative.mapStaticUploadSlab();
        int dynSlot = Dx12SceneNative.getDynamicSlotBytes();
        int statSlot = Dx12SceneNative.getStaticSlabSlotBytes();
        if (dynBuf == null || staticBuf == null || dynSlot <= 0 || statSlot <= 0) {
            Dx12SceneNative.shutdown();
            return false;
        }
        dynBuf.order(ByteOrder.LITTLE_ENDIAN);
        staticBuf.order(ByteOrder.LITTLE_ENDIAN);
        this.dynamicRing = MemorySegment.ofBuffer(dynBuf);
        this.dynamicSlotBytes = dynSlot;
        this.staticSlab = MemorySegment.ofBuffer(staticBuf);
        this.staticSlabSlotBytes = statSlot;
        this.nativeAttached = true;
        return true;
    }

    /**
     * Pure-Java test hook that attaches caller-owned {@link MemorySegment} buffers
     * without loading {@code dx12_mc.dll}.
     */
    public void attachSegments(
            MemorySegment dynamicRing,
            int dynamicSlotBytes,
            MemorySegment staticSlab,
            int staticSlabSlotBytes) {
        if (dynamicSlotBytes < 0 || staticSlabSlotBytes < 0) {
            throw new IllegalArgumentException("Slot sizes must be non-negative");
        }
        this.dynamicRing = dynamicRing;
        this.dynamicSlotBytes = dynamicSlotBytes;
        this.staticSlab = staticSlab;
        this.staticSlabSlotBytes = staticSlabSlotBytes;
        this.nativeAttached = false;
    }

    /** Detaches segments and shuts down native resources if initialized via {@link #initNative}. */
    public void shutdown() {
        boolean wasNative = this.nativeAttached;
        this.dynamicRing = null;
        this.staticSlab = null;
        this.dynamicSlotBytes = 0;
        this.staticSlabSlotBytes = 0;
        this.nativeAttached = false;
        if (wasNative && Dx12SceneNative.isLoaded()) {
            Dx12SceneNative.shutdown();
        }
    }

    public boolean isAttached() {
        return dynamicRing != null && staticSlab != null;
    }

    public boolean isReady() {
        return nativeAttached && isAttached() && Dx12SceneNative.isReady();
    }

    public MemorySegment getDynamicRing() {
        return dynamicRing;
    }

    public MemorySegment getStaticSlab() {
        return staticSlab;
    }

    public int getDynamicSlotBytes() {
        return dynamicSlotBytes;
    }

    public int getStaticSlabSlotBytes() {
        return staticSlabSlotBytes;
    }

    /** Returns the base byte offset of {@code frameSlot} inside {@link #getDynamicRing()}. */
    public long getDynamicSlotBase(int frameSlot) {
        validateFrameSlot(frameSlot);
        return (long) frameSlot * (long) dynamicSlotBytes;
    }

    /** Returns the base byte offset of {@code slabSlot} inside {@link #getStaticSlab()}. */
    public long getStaticSlabSlotBase(int slabSlot) {
        validateFrameSlot(slabSlot);
        return (long) slabSlot * (long) staticSlabSlotBytes;
    }

    /**
     * Writes one 32-byte {@code SceneCmd} into the given frame slot of {@code dynamicRing}.
     */
    public void writeCommand(
            int slot,
            int cmdIndex,
            int opcode,
            int flags,
            int arg0,
            int arg1,
            int arg2,
            int arg3,
            long payloadOffset) {
        validateFrameSlot(slot);
        MemorySegment ring = requireDynamicRing();
        long off = (long) slot * (long) dynamicSlotBytes + (long) cmdIndex * SCENE_CMD_BYTES;
        ring.set(LE_INT, off, opcode);
        ring.set(LE_INT, off + 4, flags);
        ring.set(LE_INT, off + 8, arg0);
        ring.set(LE_INT, off + 12, arg1);
        ring.set(LE_INT, off + 16, arg2);
        ring.set(LE_INT, off + 20, arg3);
        ring.set(LE_LONG, off + 24, payloadOffset);
    }

    /**
     * Writes one 96-byte instance slot into {@code dynamicRing} at {@code slotBase + byteOffset}.
     */
    public void writeInstanceSlot(
            int slot,
            int byteOffset,
            float[] mat12,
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
        validateFrameSlot(slot);
        MemorySegment ring = requireDynamicRing();
        long off = (long) slot * (long) dynamicSlotBytes + Integer.toUnsignedLong(byteOffset);
        writeInstanceAt(ring, off, mat12, 0, r, g, b, a, u0, v0, u1, v1, meshId, flags, light, texSlot);
    }

    /**
     * Writes one 192-byte {@code SectionOp} ({@code uint32 slot, flags, dstVertStart, reserved} + 176B desc)
     * into {@code dst} at {@code opIndex * SECTION_OP_BYTES}.
     */
    public static void writeSectionOp(
            MemorySegment dst,
            int opIndex,
            int sectionSlot,
            int flags,
            int dstVertStart,
            byte[] desc176) {
        long off = (long) opIndex * SECTION_OP_BYTES;
        dst.set(LE_INT, off, sectionSlot);
        dst.set(LE_INT, off + 4, flags);
        dst.set(LE_INT, off + 8, dstVertStart);
        dst.set(LE_INT, off + 12, 0);
        if (desc176 != null) {
            if (desc176.length != SECTION_DESC_BYTES) {
                throw new IllegalArgumentException(
                        "desc176 must be " + SECTION_DESC_BYTES + " bytes, got " + desc176.length);
            }
            MemorySegment.copy(desc176, 0, dst, ValueLayout.JAVA_BYTE, off + 16, SECTION_DESC_BYTES);
        }
    }

    /**
     * Writes one 24-byte {@code CopyOp} ({@code uint64 srcOffset, dstOffset, sizeBytes})
     * into {@code dst} at {@code opIndex * COPY_OP_BYTES}.
     */
    public static void writeCopyOp(
            MemorySegment dst,
            int opIndex,
            long srcOffset,
            long dstOffset,
            long sizeBytes) {
        long off = (long) opIndex * COPY_OP_BYTES;
        dst.set(LE_LONG, off, srcOffset);
        dst.set(LE_LONG, off + 8, dstOffset);
        dst.set(LE_LONG, off + 16, sizeBytes);
    }

    private static void writeInstanceAt(
            MemorySegment dst,
            long off,
            float[] mat12,
            int matOffset,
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
        for (int i = 0; i < 12; i++) {
            dst.set(LE_FLOAT, off + (i << 2), mat12[matOffset + i]);
        }
        dst.set(LE_FLOAT, off + 48, r);
        dst.set(LE_FLOAT, off + 52, g);
        dst.set(LE_FLOAT, off + 56, b);
        dst.set(LE_FLOAT, off + 60, a);
        dst.set(LE_FLOAT, off + 64, u0);
        dst.set(LE_FLOAT, off + 68, v0);
        dst.set(LE_FLOAT, off + 72, u1);
        dst.set(LE_FLOAT, off + 76, v1);
        dst.set(LE_INT, off + 80, meshId);
        dst.set(LE_INT, off + 84, flags);
        dst.set(LE_INT, off + 88, light);
        dst.set(LE_INT, off + 92, texSlot);
    }

    private MemorySegment requireDynamicRing() {
        MemorySegment ring = this.dynamicRing;
        if (ring == null) {
            throw new IllegalStateException("Dx12Scene dynamic ring is not attached");
        }
        return ring;
    }

    private static void validateFrameSlot(int frameSlot) {
        if (frameSlot < 0 || frameSlot >= FRAME_SLOTS) {
            throw new IllegalArgumentException(
                    "frameSlot out of range [0, " + (FRAME_SLOTS - 1) + "]: " + frameSlot);
        }
    }

    /**
     * Primitive-array dirty-retained instance slot pool for entities, block entities, and HUD items.
     *
     * <p>Each slot tracks a monotonically increasing epoch on mutation and a per-frame-slot
     * synced epoch across all {@link #FRAME_SLOTS} ring buffers. When a slot has not changed
     * since a frame slot last absorbed it, flushing writes <b>0 bytes</b> for that slot.
     */
    public static final class DirtyInstanceTable {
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

        public DirtyInstanceTable(int capacity) {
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
            this.syncedEpoch = new int[FRAME_SLOTS][capacity];
        }

        public int capacity() {
            return capacity;
        }

        public int activeCount() {
            return activeCount;
        }

        /** Allocates a free instance slot index, or returns {@code -1} if full. */
        public int allocate() {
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
        public void free(int id) {
            if (id < 0 || id >= capacity || !occupied[id]) {
                return;
            }
            occupied[id] = false;
            activeCount--;
            freeStack[freeTop++] = id;
            slotEpoch[id] = 0;
            for (int s = 0; s < FRAME_SLOTS; s++) {
                syncedEpoch[s][id] = 0;
            }
        }

        /** Returns the current mutation epoch for {@code id}. */
        public int getEpoch(int id) {
            return slotEpoch[id];
        }

        /** Returns {@code true} if {@code id} has un-flushed changes for {@code frameSlot}. */
        public boolean isDirtyForSlot(int id, int frameSlot) {
            return occupied[id] && slotEpoch[id] != syncedEpoch[frameSlot][id];
        }

        /**
         * Updates slot state using raw bit comparison. Does NOT advance the slot epoch
         * or trigger any GPU upload write if all fields are identical to the retained state.
         *
         * @return {@code true} if any field changed and the slot was marked dirty
         */
        public boolean update(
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
        public int flushDirtyToSlot(Dx12Scene scene, int frameSlot, int poolBaseByteOffset) {
            validateFrameSlot(frameSlot);
            MemorySegment ring = scene.requireDynamicRing();
            long slotBase = (long) frameSlot * (long) scene.dynamicSlotBytes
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
                long dstOff = slotBase + (long) id * INSTANCE_SLOT_BYTES;
                writeInstanceAt(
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
}
