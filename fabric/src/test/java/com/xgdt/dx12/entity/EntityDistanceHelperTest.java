package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class EntityDistanceHelperTest {

    @Test
    void fullPercentMatchesSelectedRenderDistanceInChunks() {
        // 8 chunks at 100% -> 8 chunks = 128 blocks
        double vs8Full = EntityDistanceHelper.computeViewScale(8, 1.0);
        assertEquals(2.0, vs8Full, 1.0e-12);
        assertTrue(EntityRenderDistCache.isWithinRenderDistance(127.5, 0.0, 0.0, 1.0, vs8Full));
        assertFalse(EntityRenderDistCache.isWithinRenderDistance(129.0, 0.0, 0.0, 1.0, vs8Full));

        // 8 chunks at 50% -> 4 chunks = 64 blocks
        double vs8Half = EntityDistanceHelper.computeViewScale(8, 0.5);
        assertEquals(1.0, vs8Half, 1.0e-12);
        assertTrue(EntityRenderDistCache.isWithinRenderDistance(63.5, 0.0, 0.0, 1.0, vs8Half));
        assertFalse(EntityRenderDistCache.isWithinRenderDistance(65.0, 0.0, 0.0, 1.0, vs8Half));
    }

    @Test
    void scalesLinearlyAboveVanillaClamp() {
        // 24 chunks at 100% -> viewScale 6.0 (384 blocks), no vanilla 2.5 cap
        double vs24 = EntityDistanceHelper.computeViewScale(24, 1.0);
        assertEquals(6.0, vs24, 1.0e-12);
        assertEquals(24.0, EntityDistanceHelper.computeDistanceChunks(24, 1.0), 1.0e-12);
        assertEquals(12.0, EntityDistanceHelper.computeDistanceChunks(24, 0.5), 1.0e-12);
    }

    @Test
    void formatsChunkLabelsClearly() {
        assertEquals("100% (8 chunks)", EntityDistanceHelper.formatOptionValue(1.0, 8));
        assertEquals("50% (4 chunks)", EntityDistanceHelper.formatOptionValue(0.5, 8));
        assertEquals("75% (6 chunks)", EntityDistanceHelper.formatOptionValue(0.75, 8));
        assertEquals("50% (4.5 chunks)", EntityDistanceHelper.formatOptionValue(0.5, 9));
        assertEquals("50% (1 chunk)", EntityDistanceHelper.formatOptionValue(0.5, 2));
    }
}
