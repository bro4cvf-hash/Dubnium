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

    /** Writes one 32-byte {@code SceneCmd} into the given frame slot of {@code dynamicRing}. */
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
        SceneSegmentWriter.writeCommand(ring, off, opcode, flags, arg0, arg1, arg2, arg3, payloadOffset);
    }

    /** Writes one 96-byte instance slot into {@code dynamicRing} at {@code slotBase + byteOffset}. */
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
        SceneSegmentWriter.writeInstanceAt(ring, off, mat12, 0, r, g, b, a, u0, v0, u1, v1, meshId, flags, light, texSlot);
    }

    /** Writes one 192-byte {@code SectionOp} into {@code dst} at {@code opIndex * SECTION_OP_BYTES}. */
    public static void writeSectionOp(
            MemorySegment dst,
            int opIndex,
            int sectionSlot,
            int flags,
            int dstVertStart,
            byte[] desc176) {
        SceneSegmentWriter.writeSectionOp(dst, opIndex, sectionSlot, flags, dstVertStart, desc176);
    }

    /** Writes one 24-byte {@code CopyOp} into {@code dst} at {@code opIndex * COPY_OP_BYTES}. */
    public static void writeCopyOp(
            MemorySegment dst,
            int opIndex,
            long srcOffset,
            long dstOffset,
            long sizeBytes) {
        SceneSegmentWriter.writeCopyOp(dst, opIndex, srcOffset, dstOffset, sizeBytes);
    }

    MemorySegment requireDynamicRing() {
        MemorySegment ring = this.dynamicRing;
        if (ring == null) {
            throw new IllegalStateException("Dx12Scene dynamic ring is not attached");
        }
        return ring;
    }

    static void validateFrameSlot(int frameSlot) {
        if (frameSlot < 0 || frameSlot >= FRAME_SLOTS) {
            throw new IllegalArgumentException(
                    "frameSlot out of range [0, " + (FRAME_SLOTS - 1) + "]: " + frameSlot);
        }
    }

    /**
     * Primitive-array dirty-retained instance slot pool for entities, block entities, and HUD items.
     */
    public static final class DirtyInstanceTable {
        private final SceneDirtyInstanceTable delegate;

        public DirtyInstanceTable(int capacity) {
            this.delegate = new SceneDirtyInstanceTable(capacity);
        }

        public int capacity() {
            return delegate.capacity();
        }

        public int activeCount() {
            return delegate.activeCount();
        }

        public int allocate() {
            return delegate.allocate();
        }

        public void free(int id) {
            delegate.free(id);
        }

        public int getEpoch(int id) {
            return delegate.getEpoch(id);
        }

        public boolean isDirtyForSlot(int id, int frameSlot) {
            return delegate.isDirtyForSlot(id, frameSlot);
        }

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
            return delegate.update(id, m12, r, g, b, a, u0, v0, u1, v1, meshId, flags, light, texSlot);
        }

        public int flushDirtyToSlot(Dx12Scene scene, int frameSlot, int poolBaseByteOffset) {
            return delegate.flushDirtyToSlot(scene, frameSlot, poolBaseByteOffset);
        }
    }
}
