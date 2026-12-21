package com.xgdt.dx12.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PrecipitationColumnCacheTest {

    private static final int NONE = 0;
    private static final int RAIN = 1;
    private static final int SNOW = 2;

    @Test
    void keyAndCoordinateHelpersWorkAcrossSigns() {
        long k1 = PrecipitationColumn.key(-12, 34);
        long k2 = PrecipitationColumn.key(12, -34);
        assertEquals(true, k1 != k2);
        assertEquals(PrecipitationColumn.key(-12, 34), k1);
        assertEquals(0, PrecipitationColumn.section(-10, 0, 24));
        assertEquals(23, PrecipitationColumn.section(500, 0, 24));
        assertEquals(0, PrecipitationColumn.section(5, 0, 0));
    }

    @Test
    void columnCachesLowWarmAndColdAltitudeBands() {
        Object biomeA = new Object();
        Object biomeB = new Object();
        PrecipitationColumn col = new PrecipitationColumn();

        assertEquals(PrecipitationColumn.UNKNOWN, col.get(biomeA, 63, 64));

        // At or below seaLevel + 17 (80)
        col.put(biomeA, 63, 70, RAIN, false);
        assertEquals(RAIN, col.get(biomeA, 63, 64));
        assertEquals(RAIN, col.get(biomeA, 63, 80));
        assertEquals(PrecipitationColumn.UNKNOWN, col.get(biomeA, 63, 81));

        // Warm upper band up to y=110
        col.put(biomeA, 63, 110, RAIN, false);
        assertEquals(RAIN, col.get(biomeA, 63, 95));
        assertEquals(RAIN, col.get(biomeA, 63, 110));
        assertEquals(PrecipitationColumn.UNKNOWN, col.get(biomeA, 63, 111));

        // Cold upper band from y=130 upward
        col.put(biomeA, 63, 130, SNOW, true);
        assertEquals(SNOW, col.get(biomeA, 63, 130));
        assertEquals(SNOW, col.get(biomeA, 63, 256));
        assertEquals(PrecipitationColumn.UNKNOWN, col.get(biomeA, 63, 120));

        // Changing biome resets column cleanly
        assertEquals(PrecipitationColumn.UNKNOWN, col.get(biomeB, 63, 70));
        col.put(biomeB, 63, 70, NONE, false);
        assertEquals(NONE, col.get(biomeB, 63, 80));
        assertEquals(PrecipitationColumn.UNKNOWN, col.get(biomeA, 63, 70));
    }

    @Test
    void cacheInvalidatesPerChunkAndOnLevelSwap() {
        PrecipitationCache<Object> cache = new PrecipitationCache<>(4);
        Object level1 = new Object();
        Object level2 = new Object();
        Object biome = new Object();
        AtomicInteger loads = new AtomicInteger();

        cache.ensureLevel(level1);
        Object[] s1 = cache.getOrComputeSections(3, -2, () -> {
            loads.incrementAndGet();
            return new Object[] { biome };
        });
        assertNotNull(s1);
        Object[] s1Hit = cache.getOrComputeSections(3, -2, () -> {
            loads.incrementAndGet();
            return new Object[] { new Object() };
        });
        assertSame(s1, s1Hit);
        assertEquals(1, loads.get());

        cache.putPrecipitationOrdinal(biome, 63, 48, 64, -32, RAIN, false);
        assertEquals(RAIN, cache.getPrecipitationOrdinal(biome, 63, 48, 64, -32));

        // Chunk invalidation drops only that chunk's section cache
        cache.invalidateChunk(3, -2);
        assertEquals(0, cache.sectionCount());
        assertEquals(RAIN, cache.getPrecipitationOrdinal(biome, 63, 48, 64, -32));

        // Level swap clears both sections and columns
        cache.ensureLevel(level2);
        assertEquals(0, cache.sectionCount());
        assertEquals(0, cache.columnCount());
        assertEquals(PrecipitationColumn.UNKNOWN, cache.getPrecipitationOrdinal(biome, 63, 48, 64, -32));
        assertNull(cache.getOrComputeSections(0, 0, () -> null));
    }
}
