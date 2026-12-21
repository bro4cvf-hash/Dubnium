package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ClientTickSlicerTest {

    private static final class FakeEntity {
        int ticks;
    }

    @Test
    void ticksEveryEntityExactlyOnceAcrossSlices() {
        ClientTickSlicer<FakeEntity> slicer = new ClientTickSlicer<>(4);
        Object world = new Object();
        List<FakeEntity> entities = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            entities.add(new FakeEntity());
        }

        slicer.beginTick(world, e -> e.ticks++);
        for (FakeEntity e : entities) {
            slicer.enqueue(e);
        }
        slicer.finishEnqueue();

        assertEquals(17, slicer.pendingCount());
        assertEquals(5, slicer.sliceBudget());

        assertEquals(5, slicer.drainSlice(world));
        assertEquals(5, slicer.drainSlice(world));
        assertEquals(5, slicer.drainSlice(world));
        assertEquals(2, slicer.drainSlice(world));
        assertEquals(0, slicer.drainSlice(world));
        assertFalse(slicer.hasPending());

        for (FakeEntity e : entities) {
            assertEquals(1, e.ticks);
        }
    }

    @Test
    void flushesLeftoverEntitiesWhenNextTickStartsEarly() {
        ClientTickSlicer<FakeEntity> slicer = new ClientTickSlicer<>(8);
        Object world = new Object();
        List<FakeEntity> entities = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            entities.add(new FakeEntity());
        }

        slicer.beginTick(world, e -> e.ticks++);
        for (FakeEntity e : entities) {
            slicer.enqueue(e);
        }
        slicer.finishEnqueue();

        // Only 2 slices drain before the next tick arrives (low FPS simulation).
        assertEquals(3, slicer.drainSlice(world));
        assertEquals(3, slicer.drainSlice(world));
        assertEquals(14, slicer.remainingCount());

        // Starting the next tick must flush all 14 leftover entities before queuing again.
        slicer.beginTick(world, e -> e.ticks++);
        assertEquals(0, slicer.pendingCount());
        for (FakeEntity e : entities) {
            assertEquals(1, e.ticks);
        }
    }

    @Test
    void clearsWithoutTickingOnWorldChangeOrUnload() {
        ClientTickSlicer<FakeEntity> slicer = new ClientTickSlicer<>(4);
        Object worldA = new Object();
        Object worldB = new Object();
        FakeEntity e1 = new FakeEntity();
        FakeEntity e2 = new FakeEntity();

        slicer.beginTick(worldA, e -> e.ticks++);
        slicer.enqueue(e1);
        slicer.enqueue(e2);
        slicer.finishEnqueue();

        // Draining against a different world discards stale references without ticking.
        assertEquals(0, slicer.drainSlice(worldB));
        assertFalse(slicer.hasPending());
        assertNull(slicer.activeLevel());
        assertEquals(0, e1.ticks);
        assertEquals(0, e2.ticks);

        // Explicit clear on unload also discards without ticking.
        slicer.beginTick(worldB, e -> e.ticks++);
        slicer.enqueue(e1);
        slicer.finishEnqueue();
        slicer.clear();
        assertFalse(slicer.hasPending());
        assertNull(slicer.activeLevel());
        assertEquals(0, e1.ticks);
    }

    @Test
    void slicesOneFlushesImmediately() {
        ClientTickSlicer<FakeEntity> slicer = new ClientTickSlicer<>(1);
        Object world = new Object();
        List<FakeEntity> entities = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            entities.add(new FakeEntity());
        }

        slicer.beginTick(world, e -> e.ticks++);
        for (FakeEntity e : entities) {
            slicer.enqueue(e);
        }
        slicer.finishEnqueue();

        assertFalse(slicer.hasPending());
        for (FakeEntity e : entities) {
            assertEquals(1, e.ticks);
        }
    }

    @Test
    void advancesCursorAndClearsSlotEvenIfTickerThrows() {
        ClientTickSlicer<FakeEntity> slicer = new ClientTickSlicer<>(2);
        Object world = new Object();
        FakeEntity boom = new FakeEntity();
        FakeEntity ok = new FakeEntity();
        AtomicInteger calls = new AtomicInteger();

        slicer.beginTick(world, e -> {
            calls.incrementAndGet();
            if (e == boom) {
                throw new IllegalStateException("boom");
            }
            e.ticks++;
        });
        slicer.enqueue(boom);
        slicer.enqueue(ok);
        slicer.finishEnqueue();

        try {
            slicer.drainSlice(world);
        } catch (IllegalStateException expected) {
            assertEquals("boom", expected.getMessage());
        }
        assertEquals(1, calls.get());
        assertEquals(1, slicer.remainingCount());

        assertEquals(1, slicer.drainSlice(world));
        assertEquals(1, ok.ticks);
        assertFalse(slicer.hasPending());
    }

    @Test
    void parsesSystemPropertiesSafely() {
        assertTrue(ClientTickSlicer.resolveEnabled(null));
        assertTrue(ClientTickSlicer.resolveEnabled(""));
        assertTrue(ClientTickSlicer.resolveEnabled("true"));
        assertFalse(ClientTickSlicer.resolveEnabled("false"));
        assertFalse(ClientTickSlicer.resolveEnabled("0"));
        assertFalse(ClientTickSlicer.resolveEnabled(null, false));
        assertFalse(ClientTickSlicer.resolveEnabled("", false));
        assertTrue(ClientTickSlicer.resolveEnabled("true", false));

        assertEquals(8, ClientTickSlicer.resolveSlices(null, 8));
        assertEquals(8, ClientTickSlicer.resolveSlices("bad", 8));
        assertEquals(1, ClientTickSlicer.resolveSlices("0", 8));
        assertEquals(1, ClientTickSlicer.resolveSlices("-5", 8));
        assertEquals(32, ClientTickSlicer.resolveSlices("99", 8));
        assertEquals(12, ClientTickSlicer.resolveSlices("12", 8));

        assertEquals(150_000L, ClientTickSlicer.resolveBudgetNs(null, 150L));
        assertEquals(150_000L, ClientTickSlicer.resolveBudgetNs("", 150L));
        assertEquals(150_000L, ClientTickSlicer.resolveBudgetNs("bad", 150L));
        assertEquals(0L, ClientTickSlicer.resolveBudgetNs("0", 150L));
        assertEquals(0L, ClientTickSlicer.resolveBudgetNs("-5", 150L));
        assertEquals(10_000L, ClientTickSlicer.resolveBudgetNs("3", 150L));
        assertEquals(50_000_000L, ClientTickSlicer.resolveBudgetNs("999999", 150L));
        assertEquals(250_000L, ClientTickSlicer.resolveBudgetNs("250", 150L));
    }

    @Test
    void expiredDeadlineStillDrainsAtLeastOneItemAndFlushFinishesRest() {
        ClientTickSlicer<FakeEntity> slicer = new ClientTickSlicer<>(2);
        Object world = new Object();
        List<FakeEntity> entities = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            entities.add(new FakeEntity());
        }

        slicer.beginTick(world, e -> e.ticks++);
        for (FakeEntity e : entities) {
            slicer.enqueue(e);
        }
        slicer.finishEnqueue();

        assertEquals(5, slicer.sliceBudget());
        long expired = System.nanoTime() - 1L;
        assertEquals(1, slicer.drainSlice(world, expired));
        assertEquals(9, slicer.remainingCount());
        assertEquals(1, entities.get(0).ticks);
        assertEquals(0, entities.get(1).ticks);

        // Zero deadline falls back to count-only slice budget.
        assertEquals(5, slicer.drainSlice(world, 0L));
        assertEquals(4, slicer.remainingCount());

        // Flushing finishes the remainder with exact 1x-per-entity ticks.
        assertEquals(4, slicer.flushRemaining(world, e -> e.ticks++));
        assertFalse(slicer.hasPending());
        for (FakeEntity e : entities) {
            assertEquals(1, e.ticks);
        }
    }
}
