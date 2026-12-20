package com.xgdt.dx12.cull;

import java.util.NoSuchElementException;

/**
 * Fixed-capacity circular list of non-negative ints using a backing {@code int[size + 2]}
 * array with {@code -1} sentinels and reusable zero-allocation forward/reverse iterators.
 *
 * <p>Because {@code backing.length == maxSize + 2} and {@code count <= maxSize}, at least
 * two {@code -1} sentinel slots always separate {@code tail} and {@code head}, allowing
 * iterators to terminate directly on the sentinel without allocating wrapper objects.
 */
public final class CircularIntList {

    private static final int SENTINEL = -1;

    private final int[] backing;
    private final int maxSize;
    private int head;
    private int tail;
    private int count;

    private final ForwardIterator forwardIterator = new ForwardIterator();
    private final ReverseIterator reverseIterator = new ReverseIterator();

    public CircularIntList(int maxSize) {
        if (maxSize < 0) {
            throw new IllegalArgumentException("maxSize must be >= 0: " + maxSize);
        }
        this.maxSize = maxSize;
        this.backing = new int[maxSize + 2];
        for (int i = 0; i < this.backing.length; i++) {
            this.backing[i] = SENTINEL;
        }
    }

    public int capacity() {
        return maxSize;
    }

    public int size() {
        return count;
    }

    public boolean isEmpty() {
        return count == 0;
    }

    public boolean isFull() {
        return count == maxSize;
    }

    /** Appends {@code value} to the tail of the ring list. */
    public void add(int value) {
        addLast(value);
    }

    /** Appends {@code value} to the tail of the ring list. */
    public void addLast(int value) {
        if (value < 0) {
            throw new IllegalArgumentException("CircularIntList values must be >= 0 (reserved sentinel -1): " + value);
        }
        if (count >= maxSize) {
            throw new IllegalStateException("CircularIntList is full (capacity=" + maxSize + ")");
        }
        backing[tail] = value;
        tail = nextIndex(tail);
        count++;
    }

    /** Prepends {@code value} to the head of the ring list. */
    public void addFirst(int value) {
        if (value < 0) {
            throw new IllegalArgumentException("CircularIntList values must be >= 0 (reserved sentinel -1): " + value);
        }
        if (count >= maxSize) {
            throw new IllegalStateException("CircularIntList is full (capacity=" + maxSize + ")");
        }
        head = prevIndex(head);
        backing[head] = value;
        count++;
    }

    /** Removes and returns the first element, or {@code -1} if empty. */
    public int removeFirst() {
        if (count == 0) {
            return SENTINEL;
        }
        int value = backing[head];
        backing[head] = SENTINEL;
        head = nextIndex(head);
        count--;
        return value;
    }

    /** Removes and returns the last element, or {@code -1} if empty. */
    public int removeLast() {
        if (count == 0) {
            return SENTINEL;
        }
        tail = prevIndex(tail);
        int value = backing[tail];
        backing[tail] = SENTINEL;
        count--;
        return value;
    }

    /** Returns the first element, or {@code -1} if empty. */
    public int getFirst() {
        return count == 0 ? SENTINEL : backing[head];
    }

    /** Returns the last element, or {@code -1} if empty. */
    public int getLast() {
        return count == 0 ? SENTINEL : backing[prevIndex(tail)];
    }

    /** Returns the element at logical offset {@code index} from {@code head}. */
    public int get(int index) {
        if (index < 0 || index >= count) {
            throw new IndexOutOfBoundsException("index=" + index + ", size=" + count);
        }
        int pos = head + index;
        if (pos >= backing.length) {
            pos -= backing.length;
        }
        return backing[pos];
    }

    /** Returns {@code true} if {@code value} is currently present in the ring list. */
    public boolean contains(int value) {
        if (value < 0 || count == 0) {
            return false;
        }
        int cursor = head;
        int cur;
        while ((cur = backing[cursor]) != SENTINEL) {
            if (cur == value) {
                return true;
            }
            cursor = nextIndex(cursor);
        }
        return false;
    }

    /** Clears all active elements in O(size) time without allocating. */
    public void clear() {
        int cursor = head;
        while (backing[cursor] != SENTINEL) {
            backing[cursor] = SENTINEL;
            cursor = nextIndex(cursor);
        }
        head = 0;
        tail = 0;
        count = 0;
    }

    /** Returns the reusable zero-allocation forward iterator reset to the head. */
    public IntIterator iterator() {
        forwardIterator.cursor = head;
        return forwardIterator;
    }

    /** Returns the reusable zero-allocation reverse iterator reset to the tail. */
    public IntIterator reverseIterator() {
        reverseIterator.cursor = prevIndex(tail);
        return reverseIterator;
    }

    private int nextIndex(int idx) {
        int next = idx + 1;
        return next == backing.length ? 0 : next;
    }

    private int prevIndex(int idx) {
        return idx == 0 ? backing.length - 1 : idx - 1;
    }

    /** Primitive int iterator avoiding boxing allocations. */
    public interface IntIterator {
        boolean hasNext();
        int nextInt();
    }

    private final class ForwardIterator implements IntIterator {
        int cursor;

        @Override
        public boolean hasNext() {
            return backing[cursor] != SENTINEL;
        }

        @Override
        public int nextInt() {
            int value = backing[cursor];
            if (value == SENTINEL) {
                throw new NoSuchElementException();
            }
            cursor = nextIndex(cursor);
            return value;
        }
    }

    private final class ReverseIterator implements IntIterator {
        int cursor;

        @Override
        public boolean hasNext() {
            return backing[cursor] != SENTINEL;
        }

        @Override
        public int nextInt() {
            int value = backing[cursor];
            if (value == SENTINEL) {
                throw new NoSuchElementException();
            }
            cursor = prevIndex(cursor);
            return value;
        }
    }
}
