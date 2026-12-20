package com.xgdt.dx12.cull;

import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Fixed-capacity array-backed queue with {@code position}/{@code limit} cursors,
 * O(1) zero-allocation {@link #clear()}, and reusable forward/reverse iterators.
 */
public final class StaticQueue<T> implements Iterable<T> {

    private final Object[] array;
    private int position;
    private int limit;

    private final ForwardIterator forwardIterator = new ForwardIterator();
    private final ReverseIterator reverseIterator = new ReverseIterator();

    public StaticQueue(int capacity) {
        if (capacity < 0) {
            throw new IllegalArgumentException("capacity must be >= 0: " + capacity);
        }
        this.array = new Object[capacity];
    }

    public void add(T element) {
        if (limit >= array.length) {
            throw new IllegalStateException("StaticQueue is full (capacity=" + array.length + ")");
        }
        array[limit++] = element;
    }

    @SuppressWarnings("unchecked")
    public T get(int index) {
        if (index < 0 || index >= limit) {
            throw new IndexOutOfBoundsException("index=" + index + ", limit=" + limit);
        }
        return (T) array[index];
    }

    @SuppressWarnings("unchecked")
    public T poll() {
        if (position >= limit) {
            return null;
        }
        return (T) array[position++];
    }

    @SuppressWarnings("unchecked")
    public T peek() {
        if (position >= limit) {
            return null;
        }
        return (T) array[position];
    }

    /** O(1) zero-allocation reset of read/write cursors. */
    public void clear() {
        position = 0;
        limit = 0;
    }

    /** Resets cursors and nulls out previously written slots so GC can reclaim elements. */
    public void clearAndNull() {
        if (limit > 0) {
            Arrays.fill(array, 0, limit, null);
        }
        position = 0;
        limit = 0;
    }

    public void resetPosition() {
        position = 0;
    }

    public int position() {
        return position;
    }

    public int limit() {
        return limit;
    }

    public int capacity() {
        return array.length;
    }

    public int size() {
        return limit - position;
    }

    public boolean isEmpty() {
        return position >= limit;
    }

    /** Returns the reusable zero-allocation forward iterator over {@code [position, limit)}. */
    @Override
    public Iterator<T> iterator() {
        forwardIterator.cursor = position;
        forwardIterator.end = limit;
        return forwardIterator;
    }

    /** Returns the reusable zero-allocation forward iterator over {@code [startPosition, limit)}. */
    public Iterator<T> iterator(int startPosition) {
        forwardIterator.cursor = startPosition;
        forwardIterator.end = limit;
        return forwardIterator;
    }

    /** Returns the reusable zero-allocation reverse iterator over {@code [limit - 1, position]}. */
    public Iterator<T> reverseIterator() {
        reverseIterator.cursor = limit - 1;
        reverseIterator.start = position;
        return reverseIterator;
    }

    private final class ForwardIterator implements Iterator<T> {
        int cursor;
        int end;

        @Override
        public boolean hasNext() {
            return cursor < end;
        }

        @Override
        @SuppressWarnings("unchecked")
        public T next() {
            if (cursor >= end) {
                throw new NoSuchElementException();
            }
            return (T) array[cursor++];
        }
    }

    private final class ReverseIterator implements Iterator<T> {
        int cursor;
        int start;

        @Override
        public boolean hasNext() {
            return cursor >= start;
        }

        @Override
        @SuppressWarnings("unchecked")
        public T next() {
            if (cursor < start) {
                throw new NoSuchElementException();
            }
            return (T) array[cursor--];
        }
    }
}
