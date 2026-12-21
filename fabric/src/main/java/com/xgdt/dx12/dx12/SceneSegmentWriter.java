package com.xgdt.dx12.dx12;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Unaligned little-endian {@link MemorySegment} writers for {@link Dx12Scene}.
 */
final class SceneSegmentWriter {
    static final ValueLayout.OfInt LE_INT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    static final ValueLayout.OfFloat LE_FLOAT =
            ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    static final ValueLayout.OfLong LE_LONG =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    private SceneSegmentWriter() {}

    static void writeCommand(
            MemorySegment ring,
            long off,
            int opcode,
            int flags,
            int arg0,
            int arg1,
            int arg2,
            int arg3,
            long payloadOffset) {
        ring.set(LE_INT, off, opcode);
        ring.set(LE_INT, off + 4, flags);
        ring.set(LE_INT, off + 8, arg0);
        ring.set(LE_INT, off + 12, arg1);
        ring.set(LE_INT, off + 16, arg2);
        ring.set(LE_INT, off + 20, arg3);
        ring.set(LE_LONG, off + 24, payloadOffset);
    }

    static void writeSectionOp(
            MemorySegment dst,
            int opIndex,
            int sectionSlot,
            int flags,
            int dstVertStart,
            byte[] desc176) {
        long off = (long) opIndex * Dx12Scene.SECTION_OP_BYTES;
        dst.set(LE_INT, off, sectionSlot);
        dst.set(LE_INT, off + 4, flags);
        dst.set(LE_INT, off + 8, dstVertStart);
        dst.set(LE_INT, off + 12, 0);
        if (desc176 != null) {
            if (desc176.length != Dx12Scene.SECTION_DESC_BYTES) {
                throw new IllegalArgumentException(
                        "desc176 must be " + Dx12Scene.SECTION_DESC_BYTES + " bytes, got " + desc176.length);
            }
            MemorySegment.copy(desc176, 0, dst, ValueLayout.JAVA_BYTE, off + 16, Dx12Scene.SECTION_DESC_BYTES);
        }
    }

    static void writeCopyOp(
            MemorySegment dst,
            int opIndex,
            long srcOffset,
            long dstOffset,
            long sizeBytes) {
        long off = (long) opIndex * Dx12Scene.COPY_OP_BYTES;
        dst.set(LE_LONG, off, srcOffset);
        dst.set(LE_LONG, off + 8, dstOffset);
        dst.set(LE_LONG, off + 16, sizeBytes);
    }

    static void writeInstanceAt(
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
}
