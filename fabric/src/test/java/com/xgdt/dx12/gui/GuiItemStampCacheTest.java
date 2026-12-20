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
