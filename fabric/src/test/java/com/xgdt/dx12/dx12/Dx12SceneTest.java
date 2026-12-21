package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * Pure-Java ABI and dirty-tracking tests for {@link Dx12Scene}.
 */
class Dx12SceneTest {
    private static final ValueLayout.OfInt LE_INT =
            ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfFloat LE_FLOAT =
            ValueLayout.JAVA_FLOAT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LE_LONG =
            ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    @Test
    void abiConstantsMatchNativeContract() {
        assertEquals(4, Dx12Scene.FRAME_SLOTS);
        assertEquals(32, Dx12Scene.SCENE_CMD_BYTES);
        assertEquals(96, Dx12Scene.INSTANCE_SLOT_BYTES);
        assertEquals(192, Dx12Scene.SECTION_OP_BYTES);
        assertEquals(176, Dx12Scene.SECTION_DESC_BYTES);
        assertEquals(24, Dx12Scene.COPY_OP_BYTES);
        assertEquals(1, Dx12Scene.CMD_CLEAR);
        assertEquals(2, Dx12Scene.CMD_TERRAIN_OPAQUE);
        assertEquals(3, Dx12Scene.CMD_TERRAIN_TRANSLUCENT);
        assertEquals(4, Dx12Scene.CMD_INSTANCES_SOLID);
        assertEquals(5, Dx12Scene.CMD_INSTANCES_TRANSLUCENT);
        assertEquals(6, Dx12Scene.CMD_PARTICLES_COMPUTE);
        assertEquals(7, Dx12Scene.CMD_ANIM_TEX_COMPUTE);
        assertEquals(8, Dx12Scene.CMD_UI_QUAD_BATCH);
        assertEquals(9, Dx12Scene.CMD_BARRIER_FLUSH);
        assertEquals(10, Dx12Scene.CMD_WEATHER_BATCH);
    }

    @Test
    void writesCommandInstanceSectionOpAndCopyOpAtExactOffsets() {
        int dynSlotBytes = 1024;
        int statSlotBytes = 1024;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment dyn = arena.allocate((long) dynSlotBytes * Dx12Scene.FRAME_SLOTS);
            MemorySegment stat = arena.allocate((long) statSlotBytes * Dx12Scene.FRAME_SLOTS);
            Dx12Scene scene = new Dx12Scene();
            scene.attachSegments(dyn, dynSlotBytes, stat, statSlotBytes);

            scene.writeCommand(2, 1, Dx12Scene.CMD_TERRAIN_OPAQUE, 0x03, 10, 20, 30, 40, 0x1_0000_0100L);
            long cmdOff = 2L * dynSlotBytes + Dx12Scene.SCENE_CMD_BYTES;
            assertEquals(Dx12Scene.CMD_TERRAIN_OPAQUE, dyn.get(LE_INT, cmdOff));
            assertEquals(0x03, dyn.get(LE_INT, cmdOff + 4));
            assertEquals(10, dyn.get(LE_INT, cmdOff + 8));
            assertEquals(20, dyn.get(LE_INT, cmdOff + 12));
            assertEquals(30, dyn.get(LE_INT, cmdOff + 16));
            assertEquals(40, dyn.get(LE_INT, cmdOff + 20));
            assertEquals(0x1_0000_0100L, dyn.get(LE_LONG, cmdOff + 24));

            float[] mat = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
            scene.writeInstanceSlot(1, 128, mat, 0.25f, 0.5f, 0.75f, 1.0f, 0.1f, 0.2f, 0.3f, 0.4f, 7, 8, 9, 10);
            long instOff = 1L * dynSlotBytes + 128;
            assertEquals(1.0f, dyn.get(LE_FLOAT, instOff));
            assertEquals(12.0f, dyn.get(LE_FLOAT, instOff + 44));
            assertEquals(0.25f, dyn.get(LE_FLOAT, instOff + 48));
            assertEquals(1.0f, dyn.get(LE_FLOAT, instOff + 60));
            assertEquals(0.1f, dyn.get(LE_FLOAT, instOff + 64));
            assertEquals(0.4f, dyn.get(LE_FLOAT, instOff + 76));
            assertEquals(7, dyn.get(LE_INT, instOff + 80));
            assertEquals(8, dyn.get(LE_INT, instOff + 84));
            assertEquals(9, dyn.get(LE_INT, instOff + 88));
            assertEquals(10, dyn.get(LE_INT, instOff + 92));

            byte[] desc = new byte[Dx12Scene.SECTION_DESC_BYTES];
            desc[0] = 0x5A;
            desc[175] = (byte) 0xA5;
            Dx12Scene.writeSectionOp(stat, 2, 42, 0x07, 1024, desc);
            long sopOff = 2L * Dx12Scene.SECTION_OP_BYTES;
            assertEquals(42, stat.get(LE_INT, sopOff));
            assertEquals(0x07, stat.get(LE_INT, sopOff + 4));
            assertEquals(1024, stat.get(LE_INT, sopOff + 8));
            assertEquals(0, stat.get(LE_INT, sopOff + 12));
            assertEquals((byte) 0x5A, stat.get(ValueLayout.JAVA_BYTE, sopOff + 16));
            assertEquals((byte) 0xA5, stat.get(ValueLayout.JAVA_BYTE, sopOff + 191));

            Dx12Scene.writeCopyOp(stat, 3, 0x1000L, 0x2000L, 0x400L);
            long copOff = 3L * Dx12Scene.COPY_OP_BYTES;
            assertEquals(0x1000L, stat.get(LE_LONG, copOff));
            assertEquals(0x2000L, stat.get(LE_LONG, copOff + 8));
            assertEquals(0x400L, stat.get(LE_LONG, copOff + 16));
        }
    }

    @Test
    void dirtyInstanceTableWritesZeroBytesWhenClean() {
        int dynSlotBytes = 1024;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment dyn = arena.allocate((long) dynSlotBytes * Dx12Scene.FRAME_SLOTS);
            MemorySegment stat = arena.allocate(256);
            Dx12Scene scene = new Dx12Scene();
            scene.attachSegments(dyn, dynSlotBytes, stat, 64);

            Dx12Scene.DirtyInstanceTable table = new Dx12Scene.DirtyInstanceTable(4);
            int id = table.allocate();
            assertTrue(id >= 0);

            float[] mat = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0};
            assertTrue(table.update(id, mat, 1, 1, 1, 1, 0, 0, 1, 1, 5, 1, 240, 0));

            // Identical update must NOT mark dirty.
            assertFalse(table.update(id, mat, 1, 1, 1, 1, 0, 0, 1, 1, 5, 1, 240, 0));

            // Each frame slot absorbs the epoch once, then writes 0 on repeat flush.
            for (int s = 0; s < Dx12Scene.FRAME_SLOTS; s++) {
                assertEquals(1, table.flushDirtyToSlot(scene, s, 0));
                assertEquals(0, table.flushDirtyToSlot(scene, s, 0));
            }

            // Mutating one field marks all frame slots dirty again.
            mat[3] = 4.0f;
            assertTrue(table.update(id, mat, 1, 1, 1, 1, 0, 0, 1, 1, 5, 1, 240, 0));
            assertEquals(1, table.flushDirtyToSlot(scene, 0, 0));
            assertEquals(4.0f, dyn.get(LE_FLOAT, 12));
            assertEquals(0, table.flushDirtyToSlot(scene, 0, 0));
        }
    }
}
