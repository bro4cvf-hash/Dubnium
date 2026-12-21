package com.xgdt.dx12.particle;

import com.google.common.collect.EvictingQueue;
import com.xgdt.dx12.entity.ClientTickSlicer;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Pure-Java countdown/remaining-count time-slicer for {@code ParticleGroup.particles}.
 *
 * <p>Spreads particle ticking across multiple render frames within each 20 Hz tick while
 * preserving exact 1x-per-tick simulation:
 * <ul>
 *   <li>Only operates on {@link ArrayDeque} / {@link EvictingQueue}; other queue types fall
 *       back to full synchronous ticking.</li>
 *   <li>On {@code ParticleEngine.tick()}, any leftover particles from the previous tick are
 *       flushed first, then {@code remaining = queue.size()} and
 *       {@code budget = ceil(remaining / slices)} are recorded before draining
 *       {@code particlesToAdd} so newly spawned particles sit at the tail past {@code remaining}
 *       and are never double-ticked early.</li>
 *   <li>On each render frame HEAD, at most {@code min(remaining, budget)} particles are popped
 *       from head, ticked, and re-enqueued at tail if still alive (dead particles are dropped
 *       and their limit count decremented).</li>
 *   <li>On {@code clearParticles()} / {@code setLevel()}, remaining counts are zeroed.</li>
 * </ul>
 *
 * <p>Toggle via {@code -Ddx12.particleTickSlicer=false} and tune slice count via
 * {@code -Ddx12.particleTickSlices=N} (default {@code 8}, clamped to {@code 1..32}).
 */
public final class ParticleTickSlicer {

    public static final boolean ENABLED =
        ClientTickSlicer.resolveEnabled(System.getProperty("dx12.particleTickSlicer"), false);
    public static final int DEFAULT_SLICES =
        ClientTickSlicer.resolveSlices(System.getProperty("dx12.particleTickSlices"), 8);

    private ParticleTickSlicer() {}

    /** Duck interface implemented by {@code ParticleGroupTickSlicerMixin}. */
    public interface SlicedGroup {
        void dx12_beginSlicedTick();

        int dx12_drainSlicedTick();

        int dx12_drainSlicedTick(long deadlineNs);

        void dx12_clearSlice();
    }

    /** Duck interface implemented by {@code ParticleEngineTickSlicerMixin}. */
    public interface SlicedEngine {
        int dx12_drainParticleSlice();

        int dx12_drainParticleSlice(long deadlineNs);

        void dx12_clearParticleSlices();

        void dx12_decrementLimit(Object particle);
    }

    /** Per-group countdown state (directly unit-testable without MC bootstrap). */
    public static final class SliceState {
        private int remaining;
        private int budget;

        public void beginTick(int queueSize, int slices) {
            if (queueSize <= 0) {
                this.remaining = 0;
                this.budget = 0;
                return;
            }
            int clamped = slices < 1 ? 1 : Math.min(slices, 32);
            this.remaining = queueSize;
            this.budget = clamped == 1 ? queueSize : (queueSize + clamped - 1) / clamped;
        }

        public int remaining() {
            return this.remaining;
        }

        public int budget() {
            return this.budget;
        }

        public boolean hasRemaining() {
            return this.remaining > 0;
        }

        public int takeSliceBudget() {
            return Math.min(this.remaining, this.budget);
        }

        public void clear() {
            this.remaining = 0;
            this.budget = 0;
        }
    }

    public static boolean supportsCycling(Queue<?> queue) {
        return queue instanceof ArrayDeque<?> || queue instanceof EvictingQueue<?>;
    }

    /**
     * Pops, ticks, and re-enqueues (if alive) up to {@code maxCount} items from {@code queue},
     * decrementing {@code state.remaining} before each tick call so newly spawned tail items
     * and exceptions never cause double-ticks or infinite loops.
     */
    public static <P> int drainCount(
            Queue<P> queue,
            SliceState state,
            int maxCount,
            Consumer<? super P> ticker,
            Predicate<? super P> isAlive,
            Consumer<? super P> onRemove) {
        return drainCount(queue, state, maxCount, ticker, isAlive, onRemove, 0L);
    }

    /**
     * Deadline-aware overload of {@link #drainCount}. Stops after {@code deadlineNs} once at
     * least 1 particle has been drained from a non-empty queue.
     */
    public static <P> int drainCount(
            Queue<P> queue,
            SliceState state,
            int maxCount,
            Consumer<? super P> ticker,
            Predicate<? super P> isAlive,
            Consumer<? super P> onRemove,
            long deadlineNs) {
        int limit = Math.min(maxCount, state.remaining);
        if (limit <= 0) {
            if (state.remaining <= 0) {
                state.clear();
            }
            return 0;
        }
        int drained = 0;
        while (drained < limit) {
            P particle = queue.poll();
            if (particle == null) {
                state.clear();
                return drained;
            }
            state.remaining--;
            drained++;
            ticker.accept(particle);
            if (isAlive.test(particle)) {
                queue.add(particle);
            } else if (onRemove != null) {
                onRemove.accept(particle);
            }
            if (deadlineNs > 0L && System.nanoTime() >= deadlineNs) {
                break;
            }
        }
        if (state.remaining <= 0) {
            state.clear();
        }
        return drained;
    }

    /** Drains up to one frame slice from {@code queue}. */
    public static <P> int drainSlice(
            Queue<P> queue,
            SliceState state,
            Consumer<? super P> ticker,
            Predicate<? super P> isAlive,
            Consumer<? super P> onRemove) {
        return drainCount(queue, state, state.takeSliceBudget(), ticker, isAlive, onRemove, 0L);
    }

    /** Drains up to one frame slice from {@code queue}, honoring {@code deadlineNs} (always >= 1). */
    public static <P> int drainSlice(
            Queue<P> queue,
            SliceState state,
            Consumer<? super P> ticker,
            Predicate<? super P> isAlive,
            Consumer<? super P> onRemove,
            long deadlineNs) {
        return drainCount(queue, state, state.takeSliceBudget(), ticker, isAlive, onRemove, deadlineNs);
    }

    /** Flushes all remaining items for the current tick from {@code queue}. */
    public static <P> int flushRemaining(
            Queue<P> queue,
            SliceState state,
            Consumer<? super P> ticker,
            Predicate<? super P> isAlive,
            Consumer<? super P> onRemove) {
        return drainCount(queue, state, state.remaining, ticker, isAlive, onRemove, 0L);
    }
}
