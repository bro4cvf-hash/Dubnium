package com.xgdt.dx12.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HudDirtyTrackerTest {

    @Test
    void detectsIdenticalFramesWithinSameTick() {
        HudDirtyTracker tracker = new HudDirtyTracker();

        tracker.recordStratum();
        tracker.recordBounds(0, 0, 182, 22);
        tracker.recordBounds(10, 10, 26, 26);
        assertTrue(tracker.finishFrame(100L, false));
        assertEquals(0, tracker.unchangedFrames());
        assertEquals(2, tracker.lastElementCount());
        assertEquals(1, tracker.lastStratumCount());

        // Same structure, same tick -> clean (not changed)
        tracker.recordStratum();
        tracker.recordBounds(0, 0, 182, 22);
        tracker.recordBounds(10, 10, 26, 26);
        assertFalse(tracker.finishFrame(100L, false));
        assertFalse(tracker.lastFrameChanged());
        assertEquals(1, tracker.unchangedFrames());

        // Another identical frame -> counter increments
        tracker.recordStratum();
        tracker.recordBounds(0, 0, 182, 22);
        tracker.recordBounds(10, 10, 26, 26);
        assertFalse(tracker.finishFrame(100L, false));
        assertEquals(2, tracker.unchangedFrames());
    }

    @Test
    void flagsChangesOnBoundsTickForceOrInvalidate() {
        HudDirtyTracker tracker = new HudDirtyTracker();

        tracker.recordStratum();
        tracker.recordBounds(0, 0, 100, 20);
        assertTrue(tracker.finishFrame(50L, false));

        // Bounds change
        tracker.recordStratum();
        tracker.recordBounds(0, 0, 101, 20);
        assertTrue(tracker.finishFrame(50L, false));
        assertEquals(0, tracker.unchangedFrames());

        // Tick advance
        tracker.recordStratum();
        tracker.recordBounds(0, 0, 101, 20);
        assertTrue(tracker.finishFrame(51L, false));

        // Force dirty
        tracker.recordStratum();
        tracker.recordBounds(0, 0, 101, 20);
        assertTrue(tracker.finishFrame(51L, true));

        // Explicit invalidate
        tracker.invalidate();
        tracker.recordStratum();
        tracker.recordBounds(0, 0, 101, 20);
        assertTrue(tracker.finishFrame(51L, false));
    }

    @Test
    void distinguishesNullElementsAndResetsCleanly() {
        HudDirtyTracker tracker = new HudDirtyTracker();

        tracker.recordStratum();
        tracker.recordNullElement();
        assertTrue(tracker.finishFrame(1L, false));
        assertEquals(1, tracker.lastElementCount());

        tracker.recordStratum();
        tracker.recordNullElement();
        assertFalse(tracker.finishFrame(1L, false));

        tracker.reset();
        assertEquals(0, tracker.lastElementCount());
        assertEquals(0, tracker.lastStratumCount());
        assertEquals(0, tracker.unchangedFrames());
        assertTrue(tracker.lastFrameChanged());
    }
}
