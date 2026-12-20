package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx12.dx12.PerfClock;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EntityRendererCacheHolderTest {

    private static final class FakeHolder implements EntityRendererCacheHolder {
        private Entry entry;

        @Override
        public Entry getDx12RendererCache() {
            return this.entry;
        }

        @Override
        public void setDx12RendererCache(Entry entry) {
            this.entry = entry;
        }
    }

    @BeforeEach
    void setUp() {
        PerfClock.resetForTest();
    }

    @Test
    void hitsOnlyOnSameSourceIdentityAndEpoch() {
        FakeHolder holder = new FakeHolder();
        assertNull(holder.getDx12RendererCache());

        Map<Object, Object> source = new HashMap<>();
        Object renderer = new Object();
        int epoch = PerfClock.resourceReloadGeneration;

        holder.setDx12RendererCache(new EntityRendererCacheHolder.Entry(source, renderer, epoch));
        EntityRendererCacheHolder.Entry cached = holder.getDx12RendererCache();

        assertNotNull(cached);
        assertTrue(cached.matches(source, epoch));
        assertSame(renderer, cached.renderer());
        assertSame(source, cached.source());
        assertEquals(epoch, cached.epoch());
    }

    @Test
    void missesWhenSourceMapIsReplacedEvenWithEqualContents() {
        FakeHolder holder = new FakeHolder();
        Map<Object, Object> mapA = new HashMap<>();
        Map<Object, Object> mapB = new HashMap<>();
        Object key = new Object();
        Object renderer = new Object();
        mapA.put(key, renderer);
        mapB.put(key, renderer);

        int epoch = PerfClock.resourceReloadGeneration;
        holder.setDx12RendererCache(new EntityRendererCacheHolder.Entry(mapA, renderer, epoch));
        EntityRendererCacheHolder.Entry cached = holder.getDx12RendererCache();

        assertTrue(cached.matches(mapA, epoch));
        assertFalse(cached.matches(mapB, epoch));
    }

    @Test
    void missesAfterResourceReloadEpochBump() {
        FakeHolder holder = new FakeHolder();
        Map<Object, Object> source = new HashMap<>();
        Object renderer = new Object();
        int initialEpoch = PerfClock.resourceReloadGeneration;

        holder.setDx12RendererCache(new EntityRendererCacheHolder.Entry(source, renderer, initialEpoch));
        assertTrue(holder.getDx12RendererCache().matches(source, PerfClock.resourceReloadGeneration));

        int nextEpoch = PerfClock.bumpResourceReloadGeneration();
        assertFalse(holder.getDx12RendererCache().matches(source, nextEpoch));
        assertFalse(holder.getDx12RendererCache().matches(source, PerfClock.resourceReloadGeneration));
    }

    @Test
    void supportsCachingNullRendererForMissingEntry() {
        FakeHolder holder = new FakeHolder();
        Map<Object, Object> source = new HashMap<>();
        int epoch = PerfClock.resourceReloadGeneration;

        holder.setDx12RendererCache(new EntityRendererCacheHolder.Entry(source, null, epoch));
        EntityRendererCacheHolder.Entry cached = holder.getDx12RendererCache();

        assertNotNull(cached);
        assertTrue(cached.matches(source, epoch));
        assertNull(cached.renderer());
    }
}
