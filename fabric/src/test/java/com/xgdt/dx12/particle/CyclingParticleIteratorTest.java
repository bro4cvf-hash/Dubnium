package com.xgdt.dx12.particle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Queue;
import org.junit.jupiter.api.Test;

class CyclingParticleIteratorTest {

    @Test
    void preservesOrderWhenNoElementsRemoved() {
        ArrayDeque<String> deque = new ArrayDeque<>(List.of("a", "b", "c", "d"));
        Iterator<String> it = CyclingParticleIterator.of(deque);
        assertNotNull(it);

        List<String> seen = new ArrayList<>();
        while (it.hasNext()) {
            seen.add(it.next());
        }
        assertEquals(List.of("a", "b", "c", "d"), seen);
        assertEquals(List.of("a", "b", "c", "d"), new ArrayList<>(deque));
    }

    @Test
    void removesElementsInO1WithoutShiftingOrDroppingSurvivors() {
        ArrayDeque<Integer> deque = new ArrayDeque<>(List.of(1, 2, 3, 4, 5, 6));
        Iterator<Integer> it = CyclingParticleIterator.of(deque);
        assertNotNull(it);

        while (it.hasNext()) {
            int val = it.next();
            if (val % 2 == 0) {
                it.remove();
            }
        }
        assertEquals(List.of(1, 3, 5), new ArrayList<>(deque));
    }

    @Test
    void handlesRemovingAllElementsAndThrowsOnInvalidState() {
        ArrayDeque<String> deque = new ArrayDeque<>(List.of("x", "y"));
        Iterator<String> it = CyclingParticleIterator.of(deque);
        assertNotNull(it);

        assertThrows(IllegalStateException.class, it::remove);
        assertEquals("x", it.next());
        it.remove();
        assertThrows(IllegalStateException.class, it::remove);
        assertEquals("y", it.next());
        it.remove();
        assertFalse(it.hasNext());
        assertThrows(NoSuchElementException.class, it::next);
        assertTrue(deque.isEmpty());
    }

    @Test
    void fallsBackForUnsupportedQueueImplementation() {
        Queue<String> list = new LinkedList<>(List.of("p", "q"));
        assertNull(CyclingParticleIterator.of(list));

        Iterator<String> fallback = CyclingParticleIterator.ofOrFallback(list);
        assertTrue(fallback.hasNext());
        assertEquals("p", fallback.next());
        fallback.remove();
        assertEquals(List.of("q"), new ArrayList<>(list));
    }
}
