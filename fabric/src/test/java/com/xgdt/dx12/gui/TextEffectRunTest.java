package com.xgdt.dx12.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TextEffectRunTest {

    private static final float Y0 = 8.0f;
    private static final float Y1 = 9.0f;
    private static final float DEPTH = 0.01f;
    private static final int COLOR = 0xFFFFFFFF;
    private static final int SHADOW_COLOR = 0xFF3F3F3F;
    private static final float SHADOW_OFFSET = 1.0f;

    @Test
    void inactiveRunRejectsMerge() {
        TextEffectRun run = new TextEffectRun();
        assertFalse(run.isActive());
        assertFalse(run.canMerge(0.0f, Y0, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
    }

    @Test
    void contiguousMatchingRectMerges() {
        TextEffectRun run = new TextEffectRun();
        run.set(0, -1.0f, Y0, 5.0f, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET);

        assertTrue(run.isActive());
        assertTrue(run.canMerge(5.0f, Y0, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
    }

    @Test
    void gapAndOverlapRejectMerge() {
        TextEffectRun run = new TextEffectRun();
        run.set(0, 0.0f, Y0, 6.0f, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET);

        assertFalse(run.canMerge(6.5f, Y0, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
        assertFalse(run.canMerge(5.5f, Y0, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
    }

    @Test
    void verticalDepthColorAndShadowMismatchesRejectMerge() {
        TextEffectRun run = new TextEffectRun();
        run.set(0, 0.0f, Y0, 6.0f, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET);

        assertFalse(run.canMerge(6.0f, Y0 + 1.0f, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
        assertFalse(run.canMerge(6.0f, Y0, Y1 + 1.0f, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
        assertFalse(run.canMerge(6.0f, Y0, Y1, DEPTH + 0.01f, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
        assertFalse(run.canMerge(6.0f, Y0, Y1, DEPTH, 0xFFFF0000, SHADOW_COLOR, SHADOW_OFFSET));
        assertFalse(run.canMerge(6.0f, Y0, Y1, DEPTH, COLOR, 0xFF000000, SHADOW_OFFSET));
        assertFalse(run.canMerge(6.0f, Y0, Y1, DEPTH, COLOR, SHADOW_COLOR, 0.5f));
    }

    @Test
    void resetInvalidatesRun() {
        TextEffectRun run = new TextEffectRun();
        run.set(2, 0.0f, Y0, 6.0f, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET);
        assertTrue(run.canMerge(6.0f, Y0, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));

        run.reset();
        assertFalse(run.isActive());
        assertEquals(-1, run.index);
        assertFalse(run.canMerge(6.0f, Y0, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
    }

    @Test
    void multiCharRunCoalescingPreservesOriginAndIndex() {
        TextEffectRun run = new TextEffectRun();
        float[] advances = {6.0f, 6.0f, 4.0f, 6.0f, 5.0f};
        float x = 0.0f;

        // First char starts at x - 1 (matching Font$PreparedTextBuilder)
        float firstX0 = x - 1.0f;
        run.set(3, firstX0, Y0, x + advances[0], Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET);
        x += advances[0];

        int merges = 0;
        for (int i = 1; i < advances.length; i++) {
            float nextX1 = x + advances[i];
            assertTrue(run.canMerge(x, Y0, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
            run.extendTo(nextX1);
            merges++;
            x = nextX1;
        }

        assertEquals(4, merges);
        assertEquals(3, run.index);
        assertEquals(-1.0f, run.x0);
        assertEquals(27.0f, run.x1);

        // Gap or color change stops coalescing
        assertFalse(run.canMerge(x + 1.0f, Y0, Y1, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
        assertFalse(run.canMerge(x, Y0, Y1, DEPTH, 0xFF00FF00, SHADOW_COLOR, SHADOW_OFFSET));
    }

    @Test
    void strikeAndUnderlineRunsTrackIndependently() {
        TextEffectRun strike = new TextEffectRun();
        TextEffectRun underline = new TextEffectRun();

        strike.set(0, -1.0f, 3.5f, 6.0f, 4.5f, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET);
        underline.set(1, -1.0f, 8.0f, 6.0f, 9.0f, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET);

        assertTrue(strike.canMerge(6.0f, 3.5f, 4.5f, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
        assertFalse(strike.canMerge(6.0f, 8.0f, 9.0f, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
        assertTrue(underline.canMerge(6.0f, 8.0f, 9.0f, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));
        assertFalse(underline.canMerge(6.0f, 3.5f, 4.5f, DEPTH, COLOR, SHADOW_COLOR, SHADOW_OFFSET));

        strike.extendTo(12.0f);
        underline.extendTo(12.0f);
        assertEquals(0, strike.index);
        assertEquals(1, underline.index);
        assertEquals(12.0f, strike.x1);
        assertEquals(12.0f, underline.x1);
    }
}
