package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class NameTagReuseTest {
    @Test
    void cachesByIdentityAndFont() {
        NameTagReuse.WidthCache cache = new NameTagReuse.WidthCache(16, 200L);
        Object fontA = new Object();
        Object fontB = new Object();
        Object key1 = new Object();
        Object key2 = new Object();

        assertEquals(NameTagReuse.NO_WIDTH, cache.get(fontA, key1, 1L, 0));

        cache.put(fontA, key1, 42, 1L, 0);
        assertEquals(42, cache.get(fontA, key1, 2L, 0));
        assertEquals(NameTagReuse.NO_WIDTH, cache.get(fontB, key1, 2L, 0));
        assertEquals(NameTagReuse.NO_WIDTH, cache.get(fontA, key2, 2L, 0));
    }

    @Test
    void invalidatesOnFontGenerationChange() {
        NameTagReuse.WidthCache cache = new NameTagReuse.WidthCache(16, 200L);
        Object font = new Object();
        Object key = new Object();

        cache.put(font, key, 55, 10L, 1);
        assertEquals(55, cache.get(font, key, 11L, 1));
        assertEquals(NameTagReuse.NO_WIDTH, cache.get(font, key, 12L, 2));
        assertEquals(0, cache.size());
    }

    @Test
    void evictsStaleEntriesAndPreservesActiveEntries() {
        NameTagReuse.WidthCache cache = new NameTagReuse.WidthCache(16, 200L);
        Object font = new Object();
        Object stale = new Object();
        Object active = new Object();

        cache.put(font, stale, 10, 0L, 0);
        cache.put(font, active, 20, 0L, 0);

        // Touch active entry at frame 150 so it remains fresh at frame 201.
        assertEquals(20, cache.get(font, active, 150L, 0));

        // Frame 201 triggers eviction of entries older than 200 frames.
        assertEquals(NameTagReuse.NO_WIDTH, cache.get(font, stale, 201L, 0));
        assertEquals(20, cache.get(font, active, 201L, 0));
        assertEquals(1, cache.size());
    }

    @Test
    void clearsWhenLimitReached() {
        NameTagReuse.WidthCache cache = new NameTagReuse.WidthCache(2, 200L);
        Object font = new Object();
        Object k1 = new Object();
        Object k2 = new Object();
        Object k3 = new Object();

        cache.put(font, k1, 1, 1L, 0);
        cache.put(font, k2, 2, 1L, 0);
        cache.put(font, k3, 3, 1L, 0);

        assertEquals(1, cache.size());
        assertEquals(NameTagReuse.NO_WIDTH, cache.get(font, k1, 2L, 0));
        assertEquals(3, cache.get(font, k3, 2L, 0));
    }
}
