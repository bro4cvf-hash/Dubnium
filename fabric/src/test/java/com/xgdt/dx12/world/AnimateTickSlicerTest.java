package com.xgdt.dx12.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AnimateTickSlicerTest {

    @Test
    void runsExact667PairsAcrossSlices() {
        AnimateTickSlicer slicer = new AnimateTickSlicer(8);
        Object world = new Object();
        Object marker = new Object();
        AtomicInteger calls = new AtomicInteger();
        AnimateTickSlicer.PairTicker ticker = (x, y, z, target) -> {
            assertEquals(10, x);
            assertEquals(64, y);
            assertEquals(-20, z);
            assertEquals(marker, target);
            calls.incrementAndGet();
        };

        slicer.beginTick(world, 10, 64, -20, marker, ticker);
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK, slicer.remaining());
        assertEquals(84, slicer.budget()); // ceil(667 / 8)

        int total = 0;
        for (int i = 0; i < 8; i++) {
            total += slicer.drainSlice(world, ticker);
        }
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK, total);
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK, calls.get());
        assertEquals(0, slicer.drainSlice(world, ticker));
        assertFalse(slicer.hasRemaining());
    }

    @Test
    void flushesRemainingPairsWhenNextTickStartsEarly() {
        AnimateTickSlicer slicer = new AnimateTickSlicer(8);
        Object world = new Object();
        AtomicInteger calls = new AtomicInteger();
        AnimateTickSlicer.PairTicker ticker = (x, y, z, target) -> calls.incrementAndGet();

        slicer.beginTick(world, 0, 0, 0, null, ticker);
        assertEquals(84, slicer.drainSlice(world, ticker));
        assertEquals(84, slicer.drainSlice(world, ticker));
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK - 168, slicer.remaining());

        // Starting the next tick must flush all leftover pairs before resetting to 667.
        slicer.beginTick(world, 1, 2, 3, null, ticker);
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK, calls.get());
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK, slicer.remaining());
    }

    @Test
    void clearsWithoutTickingOnWorldChangeOrUnload() {
        AnimateTickSlicer slicer = new AnimateTickSlicer(4);
        Object worldA = new Object();
        Object worldB = new Object();
        AtomicInteger calls = new AtomicInteger();
        AnimateTickSlicer.PairTicker ticker = (x, y, z, target) -> calls.incrementAndGet();

        slicer.beginTick(worldA, 0, 0, 0, new Object(), ticker);
        assertEquals(0, slicer.drainSlice(worldB, ticker));
        assertFalse(slicer.hasRemaining());
        assertNull(slicer.activeLevel());
        assertEquals(0, calls.get());

        slicer.beginTick(worldB, 0, 0, 0, new Object(), ticker);
        slicer.clear();
        assertFalse(slicer.hasRemaining());
        assertNull(slicer.activeLevel());
        assertEquals(0, calls.get());
    }

    @Test
    void slicesOneFlushesAllPairsImmediately() {
        AnimateTickSlicer slicer = new AnimateTickSlicer(1);
        Object world = new Object();
        AtomicInteger calls = new AtomicInteger();
        AnimateTickSlicer.PairTicker ticker = (x, y, z, target) -> calls.incrementAndGet();

        slicer.beginTick(world, 5, 5, 5, null, ticker);
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK, calls.get());
        assertFalse(slicer.hasRemaining());
    }

    @Test
    void expiredDeadlineStillDrainsAtLeastOnePairAndFlushFinishesRest() {
        AnimateTickSlicer slicer = new AnimateTickSlicer(8);
        Object world = new Object();
        AtomicInteger calls = new AtomicInteger();
        AnimateTickSlicer.PairTicker ticker = (x, y, z, target) -> calls.incrementAndGet();

        slicer.beginTick(world, 0, 0, 0, null, ticker);
        long expired = System.nanoTime() - 1L;
        assertEquals(1, slicer.drainSlice(world, ticker, expired));
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK - 1, slicer.remaining());

        // Zero deadline preserves count-only slice budget.
        assertEquals(84, slicer.drainSlice(world, ticker, 0L));
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK - 85, slicer.remaining());

        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK - 85, slicer.flushRemaining(world, ticker));
        assertEquals(AnimateTickSlicer.PAIRS_PER_TICK, calls.get());
        assertFalse(slicer.hasRemaining());
    }

    @Test
    void wallBudgetCapStopsSliceEarlyBeforeFullBudget() {
        AnimateTickSlicer slicer = new AnimateTickSlicer(2);
        Object world = new Object();
        AtomicInteger calls = new AtomicInteger();
        long looseDeadline = System.nanoTime() + 60_000_000_000L; // 60s
        AnimateTickSlicer.PairTicker slowTicker = (x, y, z, target) -> {
            calls.incrementAndGet();
            long until = System.nanoTime() + 200_000L; // ~0.2 ms per pair
            while (System.nanoTime() < until) {
                Thread.onSpinWait();
            }
        };

        slicer.beginTick(world, 0, 0, 0, null, slowTicker);
        int drained = slicer.drainSlice(world, slowTicker, looseDeadline);
        assertEquals(drained, calls.get());
        org.junit.jupiter.api.Assertions.assertTrue(drained >= 1 && drained < slicer.budget(),
            "Expected wall-budget cap to stop before full budget " + slicer.budget() + ", got " + drained);
    }
}
