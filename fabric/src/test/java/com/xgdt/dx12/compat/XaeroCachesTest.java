package com.xgdt.dx12.compat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XaeroCachesTest {
    @Test
    void minimapHudCacheGatesMovingAt60HzAndIdleAt20Hz() {
        XaeroMinimapHudCache cache = new XaeroMinimapHudCache();
        long t0 = 10_000_000_000L;

        // First render always allowed
        assertTrue(cache.shouldRedrawAndMark(t0, 0.0, 64.0, 0.0, 0.0f, 1.0));

        // Idle: blocked before 20 Hz interval, allowed at 20 Hz interval
        assertFalse(cache.shouldRedraw(t0 + XaeroMinimapHudCache.MOVING_INTERVAL_NS, 0.0, 64.0, 0.0, 0.0f, 1.0));
        assertFalse(cache.shouldRedraw(t0 + XaeroMinimapHudCache.IDLE_INTERVAL_NS - 1L, 0.0, 64.0, 0.0, 0.0f, 1.0));
        assertTrue(cache.shouldRedraw(t0 + XaeroMinimapHudCache.IDLE_INTERVAL_NS, 0.0, 64.0, 0.0, 0.0f, 1.0));

        // Moving camera position: blocked before 60 Hz interval, allowed at 60 Hz interval
        assertFalse(cache.shouldRedraw(t0 + XaeroMinimapHudCache.MOVING_INTERVAL_NS - 1L, 1.0, 64.0, 0.0, 0.0f, 1.0));
        assertTrue(cache.shouldRedraw(t0 + XaeroMinimapHudCache.MOVING_INTERVAL_NS, 1.0, 64.0, 0.0, 0.0f, 1.0));

        // Yaw change triggers 60 Hz cadence
        assertTrue(cache.shouldRedraw(t0 + XaeroMinimapHudCache.MOVING_INTERVAL_NS, 0.0, 64.0, 0.0, 5.0f, 1.0));

        // Zoom change triggers 60 Hz cadence
        assertTrue(cache.shouldRedraw(t0 + XaeroMinimapHudCache.MOVING_INTERVAL_NS, 0.0, 64.0, 0.0, 0.0f, 2.0));

        // Invalidate forces immediate redraw
        cache.invalidate();
        assertTrue(cache.shouldRedraw(t0, 0.0, 64.0, 0.0, 0.0f, 1.0));
    }

    @Test
    void radarIconCacheExpiresAfterOneSecond() {
        XaeroRadarIconCache cache = new XaeroRadarIconCache();
        long t0 = 5_000_000_000L;
        Object iconA = new Object();
        Object iconB = new Object();

        cache.put(1, iconA, t0);
        cache.put(2, iconB, t0 + 100_000_000L);
        assertEquals(2, cache.size());
        assertEquals(iconA, cache.get(1, t0 + XaeroRadarIconCache.REFRESH_NANOS - 1L));
        assertEquals(iconB, cache.get(2, t0 + XaeroRadarIconCache.REFRESH_NANOS - 1L));

        // At 1 s TTL boundary, cache clears
        assertNull(cache.get(1, t0 + XaeroRadarIconCache.REFRESH_NANOS));
        assertEquals(0, cache.size());

        // Re-populate after expiration works
        cache.put(1, iconA, t0 + XaeroRadarIconCache.REFRESH_NANOS + 10L);
        assertEquals(iconA, cache.get(1, t0 + XaeroRadarIconCache.REFRESH_NANOS + 20L));
    }

    @Test
    void regionScanGateDoubleBuffersDirtyAndScansIdleOneInEight() {
        XaeroRegionScanGate gate = new XaeroRegionScanGate();
        Object dirty = new Object();

        // Mark dirty during pass 0; not in previous yet until beginPass()
        gate.markDirty(dirty);
        assertEquals(1, gate.pendingSize());

        gate.beginPass(); // pass 1: dirty moves to previous
        assertEquals(1, gate.previousSize());
        assertEquals(0, gate.pendingSize());
        assertTrue(gate.shouldScan(dirty));

        gate.beginPass(); // pass 2: previous cleared
        assertEquals(0, gate.previousSize());

        // Over 8 consecutive idle passes, each object is scanned exactly once
        Object[] regions = new Object[64];
        for (int i = 0; i < regions.length; i++) {
            regions[i] = new Object();
        }
        int[] scanCounts = new int[regions.length];
        for (int p = 0; p < 8; p++) {
            gate.beginPass();
            for (int i = 0; i < regions.length; i++) {
                if (gate.shouldScan(regions[i])) {
                    scanCounts[i]++;
                }
            }
        }
        for (int count : scanCounts) {
            assertEquals(1, count);
        }
    }

    @Test
    void skinLayerMeshesHasExpectedQuadFloatCountAndSafeNoOp() {
        assertEquals(23, SkinLayerMeshes.QUAD_FLOATS);
        assertEquals(230, SkinLayerMeshes.floatBufferLength(10));
        float[] buf = SkinLayerMeshes.ensureCapacity(null, 4);
        assertNotNull(buf);
        assertTrue(buf.length >= 92);
        // Safe no-op when skinlayers3d is absent or args don't match
        assertFalse(SkinLayerMeshes.tryBatchRender(null));
    }
}
