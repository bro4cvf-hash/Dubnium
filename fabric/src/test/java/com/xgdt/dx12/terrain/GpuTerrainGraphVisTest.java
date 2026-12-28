package com.xgdt.dx12.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GpuTerrainGraphVisTest {

    @Test
    void graphCullFrameFlagMatchesNativeBit() {
        assertEquals(1 << 7, GpuTerrainConstants.FRAME_FLAG_GRAPH_CULL);
    }

    @Test
    void emptyOrZeroHighWaterFailsOpen() {
        GpuTerrainGraphVis gv = new GpuTerrainGraphVis();
        gv.begin(0);
        gv.finish();
        assertFalse(gv.isValid());
        assertEquals(0, gv.getWordCount());
        assertFalse(gv.upload(1234L));
    }

    @Test
    void beginWithoutMarkedSlotsFailsOpen() {
        GpuTerrainGraphVis gv = new GpuTerrainGraphVis();
        gv.begin(64);
        assertEquals(2, gv.getWordCount());
        gv.finish();
        assertFalse(gv.isValid());
        assertEquals(0, gv.getMarkedCount());
    }

    @Test
    void marksDistinctSlotsAcrossWordBoundaries() {
        GpuTerrainGraphVis gv = new GpuTerrainGraphVis();
        gv.begin(100);
        assertEquals(4, gv.getWordCount());

        gv.markSlot(0);
        gv.markSlot(31);
        gv.markSlot(32);
        gv.markSlot(99);
        gv.markSlot(32); // duplicate ignored
        gv.markSlot(-1); // out-of-range ignored
        gv.markSlot(128); // past wordCount ignored
        gv.finish();

        assertTrue(gv.isValid());
        assertEquals(4, gv.getMarkedCount());
        assertTrue(gv.isSlotMarked(0));
        assertTrue(gv.isSlotMarked(31));
        assertTrue(gv.isSlotMarked(32));
        assertTrue(gv.isSlotMarked(99));
        assertFalse(gv.isSlotMarked(1));
        assertFalse(gv.isSlotMarked(63));
        assertFalse(gv.isSlotMarked(100));
        assertEquals(0x80000001, gv.getBuffer().getInt(0));
        assertEquals(0x00000001, gv.getBuffer().getInt(4));
        assertEquals(0, gv.getBuffer().getInt(8));
        assertEquals(1 << (99 & 31), gv.getBuffer().getInt(12));
    }

    @Test
    void beginClearsPreviousMarksAndInvalidateDisables() {
        GpuTerrainGraphVis gv = new GpuTerrainGraphVis();
        gv.begin(64);
        gv.markSlot(5);
        gv.finish();
        assertTrue(gv.isValid());

        gv.begin(64);
        assertFalse(gv.isSlotMarked(5));
        gv.markSlot(33);
        gv.finish();
        assertTrue(gv.isValid());
        assertFalse(gv.isSlotMarked(5));
        assertTrue(gv.isSlotMarked(33));

        gv.invalidate();
        assertFalse(gv.isValid());
        assertEquals(0, gv.getWordCount());
        assertEquals(0, gv.getMarkedCount());
    }
}
