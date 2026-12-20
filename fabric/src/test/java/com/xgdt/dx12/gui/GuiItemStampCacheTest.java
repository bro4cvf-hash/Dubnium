package com.xgdt.dx12.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuiItemStampCacheTest {

    @Test
    void initialMissReturnsTrueThenSameStampReturnsFalse() {
        GuiItemStampCache cache = new GuiItemStampCache();
        Object key = "item:diamond_sword#glint";
        long stamp = GuiItemStampCache.computeStamp(1000L, 42, true);

        assertTrue(cache.shouldRedraw(key, stamp));
        assertFalse(cache.shouldRedraw(key, stamp));
        assertEquals(1, cache.size());
    }

    @Test
    void glintBucketAdvancesAfter60Ms() {
        GuiItemStampCache cache = new GuiItemStampCache();
        Object key = "item:enchanted_book";

        long t0 = 1200L; // bucket 20
        long s0 = GuiItemStampCache.computeStamp(t0, 0, true);
        long sSameBucket = GuiItemStampCache.computeStamp(t0 + GuiItemStampCache.GLINT_BUCKET_MS - 1L, 0, true);
        long sNextBucket = GuiItemStampCache.computeStamp(t0 + GuiItemStampCache.GLINT_BUCKET_MS, 0, true);

        assertEquals(s0, sSameBucket);
        assertNotEquals(s0, sNextBucket);

        assertTrue(cache.shouldRedraw(key, s0));
        assertFalse(cache.shouldRedraw(key, sSameBucket));
        assertTrue(cache.shouldRedraw(key, sNextBucket));
        assertFalse(cache.shouldRedraw(key, sNextBucket));
    }

    @Test
    void nonFoilStampIgnoresTimeBucket() {
        long s0 = GuiItemStampCache.computeStamp(0L, 7, false);
        long s1 = GuiItemStampCache.computeStamp(10_000L, 7, false);
        assertEquals(s0, s1);
    }

    @Test
    void spriteAnimHashChangeReturnsTrue() {
        GuiItemStampCache cache = new GuiItemStampCache();
        Object key = "item:animated";

        long s0 = GuiItemStampCache.computeStamp(1200L, 1, false);
        long s1 = GuiItemStampCache.computeStamp(1200L, 2, false);

        assertTrue(cache.shouldRedraw(key, s0));
        assertFalse(cache.shouldRedraw(key, s0));
        assertTrue(cache.shouldRedraw(key, s1));
        assertFalse(cache.shouldRedraw(key, s1));
    }

    @Test
    void packedStampEncodesReasonsAndOnlyIncludesActiveSources() {
        long foil0 = GuiItemStampCache.computePackedStamp(10L, 5L, GuiItemStampCache.FLAG_FOIL);
        long foilDiffSprite = GuiItemStampCache.computePackedStamp(99L, 5L, GuiItemStampCache.FLAG_FOIL);
        long foilDiffFrame = GuiItemStampCache.computePackedStamp(10L, 6L, GuiItemStampCache.FLAG_FOIL);

        assertEquals(foil0, foilDiffSprite);
        assertNotEquals(foil0, foilDiffFrame);
        assertEquals(GuiItemStampCache.FLAG_FOIL, foil0 & 7L);

        long sprite0 = GuiItemStampCache.computePackedStamp(10L, 5L, GuiItemStampCache.FLAG_SPRITE);
        long spriteDiffFrame = GuiItemStampCache.computePackedStamp(10L, 99L, GuiItemStampCache.FLAG_SPRITE);
        long spriteDiffTick = GuiItemStampCache.computePackedStamp(11L, 5L, GuiItemStampCache.FLAG_SPRITE);

        assertEquals(sprite0, spriteDiffFrame);
        assertNotEquals(sprite0, spriteDiffTick);
        assertEquals(GuiItemStampCache.FLAG_SPRITE, sprite0 & 7L);
    }

    @Test
    void flagGlintRemainsStableAcrossGlintFrames() {
        GuiItemStampCache cache = new GuiItemStampCache();
        Object key = "item:diamond_sword#split";

        long s0 = GuiItemStampCache.computePackedStamp(100L, 1L, GuiItemStampCache.FLAG_GLINT);
        long s1 = GuiItemStampCache.computePackedStamp(200L, 500L, GuiItemStampCache.FLAG_GLINT);

        assertEquals(s0, s1);
        assertEquals(GuiItemStampCache.FLAG_GLINT, s0 & 7L);
        assertTrue(cache.shouldRedraw(key, s0));
        assertFalse(cache.shouldRedraw(key, s1));

        // Combined FLAG_SPRITE | FLAG_GLINT still updates on sprite tick, ignoring glintFrame.
        int combined = GuiItemStampCache.FLAG_SPRITE | GuiItemStampCache.FLAG_GLINT;
        long c0 = GuiItemStampCache.computePackedStamp(10L, 1L, combined);
        long cSameTick = GuiItemStampCache.computePackedStamp(10L, 999L, combined);
        long cNextTick = GuiItemStampCache.computePackedStamp(11L, 1L, combined);
        assertEquals(c0, cSameTick);
        assertNotEquals(c0, cNextTick);
    }

    @Test
    void glintFrameAndEpochTrackSpeedAndStrengthChanges() {
        GuiItemStampCache.resetGlobalStateForTest();
        int initialEpoch = GuiItemStampCache.updateGlintStrength(0.75);
        assertEquals(0, initialEpoch);
        assertEquals(0, GuiItemStampCache.updateGlintStrength(0.75));

        int bumped = GuiItemStampCache.updateGlintStrength(0.5);
        assertEquals(1, bumped);
        assertEquals(1, GuiItemStampCache.getGlintEpoch());

        long f0 = GuiItemStampCache.computeGlintFrame(1000L, 0.5, 0);
        long f1 = GuiItemStampCache.computeGlintFrame(1000L, 0.5, bumped);
        assertEquals(f0 + 1L, f1);

        // Formula: (long)(millis * glintSpeed * 8.0) / 60L + glintEpoch
        long expected = (long) (1000L * 0.5 * 8.0) / GuiItemStampCache.GLINT_STEP_MS + 1L;
        assertEquals(expected, f1);
    }

    @Test
    void textureTickIncrementsMonotonically() {
        GuiItemStampCache.resetGlobalStateForTest();
        assertEquals(0L, GuiItemStampCache.getTextureTick());
        assertEquals(1L, GuiItemStampCache.incrementTextureTick());
        assertEquals(2L, GuiItemStampCache.incrementTextureTick());
        assertEquals(2L, GuiItemStampCache.getTextureTick());
    }

    @Test
    void resourceReloadNotificationClearsLiveCaches() {
        GuiItemStampCache cache = new GuiItemStampCache();
        Object key = "item:enchanted_pickaxe";
        long stamp = GuiItemStampCache.computePackedStamp(1L, 2L, GuiItemStampCache.FLAG_FOIL);

        assertTrue(cache.shouldRedraw(key, stamp));
        assertFalse(cache.shouldRedraw(key, stamp));

        GuiItemStampCache.notifyResourceReload();
        assertEquals(0, cache.size());
        assertTrue(cache.shouldRedraw(key, stamp));
    }

    @Test
    void clearForcesRedraw() {
        GuiItemStampCache cache = new GuiItemStampCache();
        Object key = "item:netherite_pickaxe";
        long stamp = GuiItemStampCache.computeStamp(1200L, 0, true);

        assertTrue(cache.shouldRedraw(key, stamp));
        assertFalse(cache.shouldRedraw(key, stamp));

        cache.clear();
        assertEquals(0, cache.size());
        assertTrue(cache.shouldRedraw(key, stamp));
    }

    @Test
    void capacityBoundEvictsOldestEntries() {
        GuiItemStampCache cache = new GuiItemStampCache(3);
        long stamp = GuiItemStampCache.computeStamp(600L, 0, true);

        assertTrue(cache.shouldRedraw("k1", stamp));
        assertTrue(cache.shouldRedraw("k2", stamp));
        assertTrue(cache.shouldRedraw("k3", stamp));
        assertEquals(3, cache.size());

        // Touch k1 so k2 becomes the least-recently-used entry.
        assertFalse(cache.shouldRedraw("k1", stamp));

        assertTrue(cache.shouldRedraw("k4", stamp));
        assertEquals(3, cache.size());
        assertFalse(cache.shouldRedraw("k1", stamp));
        assertFalse(cache.shouldRedraw("k3", stamp));
        assertFalse(cache.shouldRedraw("k4", stamp));
        // k2 was evicted, so it must redraw.
        assertTrue(cache.shouldRedraw("k2", stamp));
    }

    @Test
    void unstampedAndNullKeysAlwaysRedraw() {
        GuiItemStampCache cache = new GuiItemStampCache();
        long stamp = GuiItemStampCache.computeStamp(1200L, 0, true);

        assertTrue(cache.shouldRedraw("compass", stamp, false));
        assertTrue(cache.shouldRedraw("compass", stamp, false));
        assertEquals(0, cache.size());

        assertTrue(cache.shouldRedraw(null, stamp));
        assertTrue(cache.shouldRedraw(null, stamp));
    }
}
