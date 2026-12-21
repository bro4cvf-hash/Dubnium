package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class EntityRenderDistCacheTest {

    @Test
    void computesBoxSizeFromWidthAndHeight() {
        double size = EntityRenderDistCache.computeBoxSizeFromDims(0.6, 1.8);
        assertEquals((0.6 + 1.8 + 0.6) / 3.0, size, 1.0e-12);
    }

    @Test
    void distanceThresholdRespectsViewScaleAndNaN() {
        // Player-sized entity: boxSize = 1.0, base limit = 64.0
        assertTrue(EntityRenderDistCache.isWithinRenderDistance(63.9, 0.0, 0.0, 1.0, 1.0));
        assertFalse(EntityRenderDistCache.isWithinRenderDistance(65.0, 0.0, 0.0, 1.0, 1.0));

        // Double viewScale doubles the threshold
        assertTrue(EntityRenderDistCache.isWithinRenderDistance(120.0, 0.0, 0.0, 1.0, 2.0));
        assertFalse(EntityRenderDistCache.isWithinRenderDistance(130.0, 0.0, 0.0, 1.0, 2.0));

        // NaN boxSize falls back to 1.0 just like vanilla Entity.shouldRenderAtSqrDistance
        assertTrue(EntityRenderDistCache.isWithinRenderDistance(60.0, 0.0, 0.0, Double.NaN, 1.0));
        assertFalse(EntityRenderDistCache.isWithinRenderDistance(70.0, 0.0, 0.0, Double.NaN, 1.0));
    }

    @Test
    void canSkipOutOfRangeUsesRelativeDelta() {
        assertFalse(EntityRenderDistCache.canSkipOutOfRange(
            10.0, 64.0, 10.0,
            10.0, 64.0, 40.0,
            0.6, 1.8, 1.0));
        assertTrue(EntityRenderDistCache.canSkipOutOfRange(
            10.0, 64.0, 10.0,
            10.0, 64.0, 120.0,
            0.6, 1.8, 1.0));
    }

    @Test
    void nonVanillaClassIsRejected() {
        assertFalse(EntityRenderDistCache.isEligibleVanillaClass(Object.class));
        assertFalse(EntityRenderDistCache.isEligibleVanillaClass(String.class));
        assertFalse(EntityRenderDistCache.isEligibleVanillaClass(EntityRenderDistCacheTest.class));
    }
}
