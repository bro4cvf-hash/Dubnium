package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class DistantEntityTickPolicyTest {

    @Test
    void resolvesAndClampsConfig() {
        assertEquals(48.0, DistantEntityTickPolicy.resolveDist(null, 48.0));
        assertEquals(16.0, DistantEntityTickPolicy.resolveDist("4", 48.0));
        assertEquals(256.0, DistantEntityTickPolicy.resolveDist("512", 48.0));
        assertEquals(48.0, DistantEntityTickPolicy.resolveDist("nan", 48.0));
        assertEquals(4, DistantEntityTickPolicy.resolveDivisor(" ", 4));
        assertEquals(1, DistantEntityTickPolicy.resolveDivisor("0", 4));
        assertEquals(16, DistantEntityTickPolicy.resolveDivisor("99", 4));
    }

    @Test
    void neverThrottlesNearVisibleOrExemptEntities() {
        DistantEntityTickPolicy policy = new DistantEntityTickPolicy(true, 48.0, 4);
        Object world = new Object();
        for (int i = 0; i < 8; i++) {
            long tick = policy.beginTick(world);
            assertFalse(policy.shouldSkipTick(10, 10.0 * 10.0, false, false, tick));
            assertFalse(policy.shouldSkipTick(11, 100.0 * 100.0, true, true, tick));
        }
        assertEquals(0, policy.skippedCount());
    }

    @Test
    void throttlesDistantOrOccludedAtDivisorRateAndTracksWakeSnap() {
        DistantEntityTickPolicy policy = new DistantEntityTickPolicy(true, 48.0, 4);
        Object world = new Object();
        int ticked = 0;
        int skipped = 0;
        for (int i = 0; i < 16; i++) {
            long tick = policy.beginTick(world);
            if (policy.shouldSkipTick(7, 64.0 * 64.0, false, false, tick)) {
                skipped++;
            } else {
                ticked++;
            }
        }
        assertEquals(4, ticked);
        assertEquals(12, skipped);
        assertTrue(policy.consumeWasSkipped(7));
        assertFalse(policy.consumeWasSkipped(7));
        assertEquals(0, policy.skippedCount());

        long tick = policy.beginTick(world);
        assertTrue(policy.shouldSkipTick(9, 12.0 * 12.0, true, false, tick)
            || policy.shouldSkipTick(9, 12.0 * 12.0, true, false, tick + 1));
    }

    @Test
    void clearsOnLevelChangeAndHandlesRehash() {
        DistantEntityTickPolicy policy = new DistantEntityTickPolicy(true, 48.0, 4);
        Object worldA = new Object();
        Object worldB = new Object();
        long tick = policy.beginTick(worldA);
        for (int id = 1; id < 400; id++) {
            policy.shouldSkipTick(id, 80.0 * 80.0, false, false, tick);
        }
        assertTrue(policy.skippedCount() > 200);
        policy.beginTick(worldB);
        assertEquals(0, policy.skippedCount());
        assertFalse(policy.consumeWasSkipped(1));
    }
}
