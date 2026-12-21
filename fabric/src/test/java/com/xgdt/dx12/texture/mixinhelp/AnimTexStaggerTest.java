package com.xgdt.dx12.texture.mixinhelp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AnimTexStaggerTest {

    @Test
    void resolvesAndClampsFrameCount() {
        assertEquals(4, AnimTexStagger.resolveFrames(null, 4));
        assertEquals(4, AnimTexStagger.resolveFrames(" ", 4));
        assertEquals(4, AnimTexStagger.resolveFrames("bad", 4));
        assertEquals(1, AnimTexStagger.resolveFrames("0", 4));
        assertEquals(1, AnimTexStagger.resolveFrames("1", 4));
        assertEquals(6, AnimTexStagger.resolveFrames("6", 4));
        assertEquals(8, AnimTexStagger.resolveFrames("99", 4));
    }

    @Test
    void computesExactSlicesCoveringAllDirtySprites() {
        assertFalse(AnimTexStagger.shouldStagger(10, 1));
        assertFalse(AnimTexStagger.shouldStagger(4, 4));
        assertTrue(AnimTexStagger.shouldStagger(5, 4));

        int total = 17;
        int frames = 4;
        int slice = AnimTexStagger.computeSliceCount(total, frames);
        assertEquals(5, slice);

        int cursor = 0;
        int batches = 0;
        while (cursor < total) {
            int end = AnimTexStagger.nextSliceEnd(cursor, slice, total);
            assertTrue(end > cursor && end <= total);
            cursor = end;
            batches++;
        }
        assertEquals(total, cursor);
        assertEquals(4, batches);
    }

    @Test
    void handlesZeroAndDisabledGracefully() {
        assertEquals(0, AnimTexStagger.computeSliceCount(0, 4));
        assertEquals(10, AnimTexStagger.computeSliceCount(10, 1));
        assertEquals(3, AnimTexStagger.computeSliceCount(3, 4));
        assertEquals(10, AnimTexStagger.nextSliceEnd(10, 4, 10));
    }
}
