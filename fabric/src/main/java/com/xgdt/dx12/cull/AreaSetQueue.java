package com.xgdt.dx12.cull;

import java.util.Arrays;
import java.util.Iterator;
import java.util.function.ToIntFunction;

/**
 * Deduplicated fixed-capacity queue combining a dense {@code int[]} bitset
 * ({@code word = idx >> 5}, {@code mask = 1 << (idx & 31)}) with a {@link StaticQueue}.
 *
 * <p>Zero allocations after construction; call {@link #clear()} between traversal passes.
 */
public final class AreaSetQueue<T> implements Iterable<T> {

    private final StaticQueue<T> queue;
    private final int[] bitset;
    private final int capacity;
    private final ToIntFunction<T> indexExtractor;

    public AreaSetQueue(int capacity) {
        this(capacity, null);
    }

    public AreaSetQueue(int capacity, ToIntFunction<T> indexExtractor) {
        if (capacity < 0) {
            throw new IllegalArgumentException("capacity must be >= 0: " + capacity);
        }
        this.capacity = capacity;
        this.queue = new StaticQueue<>(capacity);
        this.bitset = new int[(capacity + 31) >> 5];
        this.indexExtractor = indexExtractor;
    }

    /**
     * Enqueues {@code item} under {@code index} if {@code index} has not already been seen
     * since the last {@link #clear()}.
     *
     * @return {@code true} if newly inserted, {@code false} if already present
     */
    public boolean add(int index, T item) {
        checkIndex(index);
        int wordIdx = index >> 5;
        int mask = 1 << (index & 31);
        if ((bitset[wordIdx] & mask) != 0) {
            return false;
        }
        bitset[wordIdx] |= mask;
        queue.add(item);
        return true;
    }

    /**
     * Convenience overload using the configured {@code indexExtractor}.
     *
     * @return {@code true} if newly inserted, {@code false} if already present
     */
    public boolean add(T item) {
        if (indexExtractor == null) {
            throw new IllegalStateException("AreaSetQueue has no indexExtractor; use add(int, T)");
        }
        return add(indexExtractor.applyAsInt(item), item);
    }

    public boolean contains(int index) {
        checkIndex(index);
        return (bitset[index >> 5] & (1 << (index & 31))) != 0;
    }

    public T poll() {
        return queue.poll();
    }

    public T peek() {
        return queue.peek();
    }

    public T get(int i) {
        return queue.get(i);
    }

    public int size() {
        return queue.size();
    }

    public int limit() {
        return queue.limit();
    }

    public int position() {
        return queue.position();
    }

    public int capacity() {
        return capacity;
    }

    public boolean isEmpty() {
        return queue.isEmpty();
    }

    public void clear() {
        Arrays.fill(bitset, 0);
        queue.clear();
    }

    public void clearAndNull() {
        Arrays.fill(bitset, 0);
        queue.clearAndNull();
    }

    @Override
    public Iterator<T> iterator() {
        return queue.iterator();
    }

    public Iterator<T> reverseIterator() {
        return queue.reverseIterator();
    }

    private void checkIndex(int index) {
        if (index < 0 || index >= capacity) {
            throw new IndexOutOfBoundsException("index=" + index + ", capacity=" + capacity);
        }
    }
}
