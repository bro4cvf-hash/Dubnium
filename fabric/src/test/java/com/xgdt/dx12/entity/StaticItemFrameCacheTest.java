package com.xgdt.dx12.entity;

import com.xgdt.dx12.entity.StaticItemFrameCache.CachedFrameState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Objects;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticItemFrameCacheTest {

    private static final Object LEVEL_A = new Object();
    private static final Object LEVEL_B = new Object();
    private static final Object DIR_NORTH = new Object();
    private static final Object DIR_SOUTH = new Object();
    private static final BiPredicate<Object, Object> EQ = Objects::equals;

    @BeforeEach
    void setUp() {
        StaticItemFrameCache.clear();
        StaticItemFrameCache.resetStats();
        StaticItemFrameCache.ensureLevel(LEVEL_A);
    }

    private static void putEntry(
            int id, Object level, double x, double y, double z,
            Object dir, int rotation, boolean glow, boolean invisible,
            int light, int outline, Object item, int count,
            Object framePayload, Object itemPayload) {
        StaticItemFrameCache.put(new CachedFrameState(
                id, StaticItemFrameCache.epoch(), level,
                x, y, z, dir, rotation, glow, invisible,
                light, outline, item, count, framePayload, itemPayload));
    }

    @Test
    void cacheHitReusesPayloads() {
        Object model = new Object();
        Object itemState = new Object();
        putEntry(1, LEVEL_A, 1.5, 64.5, -2.5, DIR_NORTH, 0, false, false, 0x00F000F0, 0, "diamond", 1, model, itemState);

        CachedFrameState hit = StaticItemFrameCache.getIfValid(
                1, LEVEL_A, 1.5, 64.5, -2.5, DIR_NORTH, 0, false, false, 0x00F000F0, 0, "diamond", 1, EQ);

        assertNotNull(hit);
        assertSame(model, hit.frameModelPayload);
        assertSame(itemState, hit.itemRenderPayload);
        assertEquals(1L, StaticItemFrameCache.hits());
        assertEquals(0L, StaticItemFrameCache.misses());
    }

    @Test
    void rotationChangeInvalidates() {
        putEntry(2, LEVEL_A, 0, 64, 0, DIR_NORTH, 1, false, false, 0, 0, "sword", 1, new Object(), new Object());

        assertNull(StaticItemFrameCache.getIfValid(
                2, LEVEL_A, 0, 64, 0, DIR_NORTH, 2, false, false, 0, 0, "sword", 1, EQ));
        assertEquals(1L, StaticItemFrameCache.misses());
    }

    @Test
    void itemChangeAndCountChangeInvalidate() {
        putEntry(3, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "apple", 1, new Object(), new Object());

        assertNull(StaticItemFrameCache.getIfValid(
                3, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "golden_apple", 1, EQ));
        assertNull(StaticItemFrameCache.getIfValid(
                3, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "apple", 2, EQ));
    }

    @Test
    void glowAndInvisibilityAndDirectionToggleInvalidate() {
        putEntry(4, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "book", 1, new Object(), new Object());

        assertNull(StaticItemFrameCache.getIfValid(
                4, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, true, false, 0, 0, "book", 1, EQ));
        assertNull(StaticItemFrameCache.getIfValid(
                4, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, false, true, 0, 0, "book", 1, EQ));
        assertNull(StaticItemFrameCache.getIfValid(
                4, LEVEL_A, 0, 64, 0, DIR_SOUTH, 0, false, false, 0, 0, "book", 1, EQ));
    }

    @Test
    void lightChangeInvalidates() {
        putEntry(5, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, false, false, 0x00400040, 0, "torch", 1, new Object(), new Object());

        assertNull(StaticItemFrameCache.getIfValid(
                5, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, false, false, 0x00F00040, 0, "torch", 1, EQ));
    }

    @Test
    void levelChangeAndClearAdvanceEpochAndEmptyCache() {
        int startEpoch = StaticItemFrameCache.epoch();
        putEntry(6, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "map", 1, new Object(), new Object());
        assertEquals(1, StaticItemFrameCache.size());

        assertNull(StaticItemFrameCache.getIfValid(
                6, LEVEL_B, 0, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "map", 1, EQ));
        assertEquals(0, StaticItemFrameCache.size());
        assertTrue(StaticItemFrameCache.epoch() > startEpoch);

        int beforeClear = StaticItemFrameCache.epoch();
        putEntry(7, LEVEL_B, 0, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "iron", 1, new Object(), new Object());
        StaticItemFrameCache.clear();
        assertEquals(0, StaticItemFrameCache.size());
        assertEquals(beforeClear + 1, StaticItemFrameCache.epoch());
    }

    @Test
    void maxEntriesCapEvictsOldest() {
        for (int i = 0; i < StaticItemFrameCache.MAX_ENTRIES + 5; i++) {
            putEntry(i, LEVEL_A, i, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "stick", 1, new Object(), new Object());
        }
        assertEquals(StaticItemFrameCache.MAX_ENTRIES, StaticItemFrameCache.size());

        // Oldest 5 entries (0..4) should be evicted.
        assertNull(StaticItemFrameCache.getIfValid(
                0, LEVEL_A, 0, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "stick", 1, EQ));
        // Newest entry should still be cached.
        int newest = StaticItemFrameCache.MAX_ENTRIES + 4;
        assertNotNull(StaticItemFrameCache.getIfValid(
                newest, LEVEL_A, newest, 64, 0, DIR_NORTH, 0, false, false, 0, 0, "stick", 1, EQ));
    }
}
