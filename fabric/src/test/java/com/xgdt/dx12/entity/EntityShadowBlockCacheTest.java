package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.xgdt.dx12.dx12.PerfClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EntityShadowBlockCacheTest {

    private EntityShadowBlockCache cache;

    @BeforeEach
    void setUp() {
        PerfClock.resetForTest();
        cache = new EntityShadowBlockCache();
    }

    @Test
    void sameTickHitReturnsCachedEntry() {
        Object level = new Object();
        Object shape = new Object();
        long posKey = 0x0010_0020_0030L;

        assertNull(cache.get(level, posKey));
        EntityShadowBlockCache.Entry stored =
                cache.put(level, posKey, new EntityShadowBlockCache.Entry(shape, 12));

        EntityShadowBlockCache.Entry hit = cache.get(level, posKey);
        assertSame(stored, hit);
        assertSame(shape, hit.shape());
        assertEquals(12, hit.brightness());
        assertEquals(1, cache.size());
    }

    @Test
    void tickAdvanceInvalidatesCache() {
        Object level = new Object();
        long posKey = 42L;
        cache.put(level, posKey, new EntityShadowBlockCache.Entry(new Object(), 15));
        assertEquals(1, cache.size());

        PerfClock.advanceTick();

        assertNull(cache.get(level, posKey));
        assertEquals(0, cache.size());
    }

    @Test
    void levelChangeInvalidatesCache() {
        Object levelA = new Object();
        Object levelB = new Object();
        long posKey = 99L;
        cache.put(levelA, posKey, new EntityShadowBlockCache.Entry(new Object(), 10));
        assertEquals(1, cache.size());

        assertNull(cache.get(levelB, posKey));
        assertEquals(0, cache.size());
    }

    @Test
    void noneSentinelDistinguishedFromMiss() {
        Object level = new Object();
        long posInvisible = 1L;
        long posNullStored = 2L;
        long posMiss = 3L;

        cache.putNone(level, posInvisible);
        EntityShadowBlockCache.Entry storedNull = cache.put(level, posNullStored, null);

        assertSame(EntityShadowBlockCache.NONE, cache.get(level, posInvisible));
        assertSame(EntityShadowBlockCache.NONE, storedNull);
        assertSame(EntityShadowBlockCache.NONE, cache.get(level, posNullStored));
        assertNull(cache.get(level, posMiss));
        assertEquals(2, cache.size());
    }
}
