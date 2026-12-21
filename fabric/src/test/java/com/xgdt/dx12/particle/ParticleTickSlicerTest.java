package com.xgdt.dx12.particle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.common.collect.EvictingQueue;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ParticleTickSlicerTest {

    private static final class FakeParticle {
        int ticks;
        boolean alive = true;
        final boolean diesOnTick;

        FakeParticle(boolean diesOnTick) {
            this.diesOnTick = diesOnTick;
        }
    }

    @Test
    void supportsOnlyArrayDequeAndEvictingQueue() {
        assertTrue(ParticleTickSlicer.supportsCycling(new ArrayDeque<>()));
        assertTrue(ParticleTickSlicer.supportsCycling(EvictingQueue.create(16)));
        assertFalse(ParticleTickSlicer.supportsCycling(new LinkedList<>()));
    }

    @Test
    void ticksEveryParticleExactlyOnceAcrossSlicesAndRemovesDead() {
        Queue<FakeParticle> queue = new ArrayDeque<>();
        List<FakeParticle> all = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            FakeParticle p = new FakeParticle(i % 5 == 0);
            queue.add(p);
            all.add(p);
        }
        ParticleTickSlicer.SliceState state = new ParticleTickSlicer.SliceState();
        AtomicInteger removed = new AtomicInteger();

        state.beginTick(queue.size(), 4);
        assertEquals(17, state.remaining());
        assertEquals(5, state.budget());

        assertEquals(5, ParticleTickSlicer.drainSlice(
            queue, state, p -> { p.ticks++; if (p.diesOnTick) p.alive = false; }, p -> p.alive, p -> removed.incrementAndGet()));
        assertEquals(5, ParticleTickSlicer.drainSlice(
            queue, state, p -> { p.ticks++; if (p.diesOnTick) p.alive = false; }, p -> p.alive, p -> removed.incrementAndGet()));
        assertEquals(5, ParticleTickSlicer.drainSlice(
            queue, state, p -> { p.ticks++; if (p.diesOnTick) p.alive = false; }, p -> p.alive, p -> removed.incrementAndGet()));
        assertEquals(2, ParticleTickSlicer.drainSlice(
            queue, state, p -> { p.ticks++; if (p.diesOnTick) p.alive = false; }, p -> p.alive, p -> removed.incrementAndGet()));
        assertEquals(0, ParticleTickSlicer.drainSlice(
            queue, state, p -> p.ticks++, p -> p.alive, p -> removed.incrementAndGet()));

        assertFalse(state.hasRemaining());
        assertEquals(4, removed.get()); // indices 0, 5, 10, 15
        assertEquals(13, queue.size());
        for (FakeParticle p : all) {
            assertEquals(1, p.ticks);
        }
    }

    @Test
    void flushesLeftoverParticlesOnLowFpsWithoutDroppingTicks() {
        Queue<FakeParticle> queue = new ArrayDeque<>();
        List<FakeParticle> all = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            FakeParticle p = new FakeParticle(false);
            queue.add(p);
            all.add(p);
        }
        ParticleTickSlicer.SliceState state = new ParticleTickSlicer.SliceState();
        state.beginTick(queue.size(), 8);

        assertEquals(3, ParticleTickSlicer.drainSlice(queue, state, p -> p.ticks++, p -> p.alive, null));
        assertEquals(3, ParticleTickSlicer.drainSlice(queue, state, p -> p.ticks++, p -> p.alive, null));
        assertEquals(14, state.remaining());

        // Low FPS: next tick starts early and flushes all 14 remaining.
        assertEquals(14, ParticleTickSlicer.flushRemaining(queue, state, p -> p.ticks++, p -> p.alive, null));
        assertFalse(state.hasRemaining());
        for (FakeParticle p : all) {
            assertEquals(1, p.ticks);
        }
    }

    @Test
    void doesNotDoubleTickNewlyAddedTailParticles() {
        Queue<FakeParticle> queue = new ArrayDeque<>();
        FakeParticle existing1 = new FakeParticle(false);
        FakeParticle existing2 = new FakeParticle(false);
        FakeParticle spawnedDuringTick = new FakeParticle(false);
        FakeParticle addedAfterSnapshot = new FakeParticle(false);
        queue.add(existing1);
        queue.add(existing2);

        ParticleTickSlicer.SliceState state = new ParticleTickSlicer.SliceState();
        state.beginTick(queue.size(), 2); // remaining=2, budget=1

        // Added right after snapshot (mirrors ParticleEngine.particlesToAdd drain).
        queue.add(addedAfterSnapshot);

        // Drain both slices; existing1 spawns a new particle at tail while ticking.
        assertEquals(1, ParticleTickSlicer.drainSlice(queue, state, p -> {
            p.ticks++;
            if (p == existing1) {
                queue.add(spawnedDuringTick);
            }
        }, p -> p.alive, null));
        assertEquals(1, ParticleTickSlicer.drainSlice(queue, state, p -> p.ticks++, p -> p.alive, null));
        assertEquals(0, ParticleTickSlicer.drainSlice(queue, state, p -> p.ticks++, p -> p.alive, null));

        assertEquals(1, existing1.ticks);
        assertEquals(1, existing2.ticks);
        assertEquals(0, addedAfterSnapshot.ticks);
        assertEquals(0, spawnedDuringTick.ticks);
        assertEquals(4, queue.size());
    }

    @Test
    void clearsStateSafelyOnLevelClearOrUnload() {
        Queue<FakeParticle> queue = new ArrayDeque<>();
        queue.add(new FakeParticle(false));
        queue.add(new FakeParticle(false));
        ParticleTickSlicer.SliceState state = new ParticleTickSlicer.SliceState();
        state.beginTick(queue.size(), 2);
        assertTrue(state.hasRemaining());

        state.clear();
        queue.clear();
        assertFalse(state.hasRemaining());
        assertEquals(0, state.budget());
        assertEquals(0, ParticleTickSlicer.drainSlice(queue, state, p -> p.ticks++, p -> p.alive, null));
    }

    @Test
    void decrementsRemainingEvenIfTickerThrows() {
        Queue<FakeParticle> queue = new ArrayDeque<>();
        FakeParticle boom = new FakeParticle(false);
        FakeParticle ok = new FakeParticle(false);
        queue.add(boom);
        queue.add(ok);
        ParticleTickSlicer.SliceState state = new ParticleTickSlicer.SliceState();
        state.beginTick(queue.size(), 2);

        assertThrows(IllegalStateException.class, () ->
            ParticleTickSlicer.drainSlice(queue, state, p -> {
                if (p == boom) {
                    throw new IllegalStateException("boom");
                }
                p.ticks++;
            }, p -> p.alive, null));
        assertEquals(1, state.remaining());

        assertEquals(1, ParticleTickSlicer.drainSlice(queue, state, p -> p.ticks++, p -> p.alive, null));
        assertEquals(1, ok.ticks);
        assertFalse(state.hasRemaining());
    }

    @Test
    void expiredDeadlineStillDrainsAtLeastOneParticleAndFlushFinishesRest() {
        Queue<FakeParticle> queue = new ArrayDeque<>();
        List<FakeParticle> all = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            FakeParticle p = new FakeParticle(false);
            queue.add(p);
            all.add(p);
        }
        ParticleTickSlicer.SliceState state = new ParticleTickSlicer.SliceState();
        state.beginTick(queue.size(), 2); // budget=5

        long expired = System.nanoTime() - 1L;
        assertEquals(1, ParticleTickSlicer.drainSlice(queue, state, p -> p.ticks++, p -> p.alive, null, expired));
        assertEquals(9, state.remaining());

        // Zero deadline preserves count-only slice budget.
        assertEquals(5, ParticleTickSlicer.drainSlice(queue, state, p -> p.ticks++, p -> p.alive, null, 0L));
        assertEquals(4, state.remaining());

        assertEquals(4, ParticleTickSlicer.flushRemaining(queue, state, p -> p.ticks++, p -> p.alive, null));
        assertFalse(state.hasRemaining());
        for (FakeParticle p : all) {
            assertEquals(1, p.ticks);
        }
    }
}
