package com.xgdt.dx12.particle;

import com.google.common.collect.EvictingQueue;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Queue;

/**
 * O(1) cycling iterator for {@link ArrayDeque} and {@link EvictingQueue} particle containers.
 *
 * <p>MC 26.2 {@code ParticleGroup#tickParticles()} iterates an {@link ArrayDeque} (capacity
 * 16384) and calls {@link Iterator#remove()} on dead particles, which shifts elements in O(n)
 * (O(n^2) when many particles expire in the same tick). This iterator pops each element from
 * the head in O(1), skips re-enqueue on {@link #remove()}, and re-appends survivors to the tail
 * in O(1) on the next {@link #hasNext()} / {@link #next()} call.
 */
public final class CyclingParticleIterator<P> implements Iterator<P> {
    private final Queue<P> queue;
    private int remaining;
    private P current;

    private CyclingParticleIterator(Queue<P> queue) {
        this.queue = queue;
        this.remaining = queue.size();
    }

    /**
     * Returns a {@link CyclingParticleIterator} if {@code particles} is an {@link ArrayDeque}
     * or {@link EvictingQueue}, otherwise returns {@code null}.
     */
    @SuppressWarnings("unchecked")
    public static <P> Iterator<P> of(Iterable<P> particles) {
        if (particles instanceof ArrayDeque<?> || particles instanceof EvictingQueue<?>) {
            return new CyclingParticleIterator<>((Queue<P>) particles);
        }
        return null;
    }

    /**
     * Returns a {@link CyclingParticleIterator} for supported queues, or falls back to
     * {@code queue.iterator()} for custom/modded {@link Queue} implementations.
     */
    public static <P> Iterator<P> ofOrFallback(Queue<P> queue) {
        Iterator<P> fast = of(queue);
        return fast != null ? fast : queue.iterator();
    }

    @Override
    public boolean hasNext() {
        requeue();
        return this.remaining > 0;
    }

    @Override
    public P next() {
        requeue();
        if (this.remaining <= 0) {
            throw new NoSuchElementException();
        }
        this.remaining--;
        this.current = this.queue.remove();
        return this.current;
    }

    @Override
    public void remove() {
        if (this.current == null) {
            throw new IllegalStateException();
        }
        this.current = null;
    }

    private void requeue() {
        if (this.current != null) {
            this.queue.add(this.current);
            this.current = null;
        }
    }
}
