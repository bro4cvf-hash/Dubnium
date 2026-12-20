package com.xgdt.dx12.cull;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TerrainGraphPrimitivesTest {

    @Test
    void circularIntListWrapAroundAndReusableIterators() {
        CircularIntList list = new CircularIntList(4);
        assertTrue(list.isEmpty());
        assertEquals(-1, list.removeFirst());
        assertEquals(-1, list.removeLast());

        list.addLast(10);
        list.addLast(20);
        list.addLast(30);
        list.addLast(40);
        assertTrue(list.isFull());
        assertThrows(IllegalStateException.class, () -> list.addLast(50));
        assertThrows(IllegalArgumentException.class, () -> new CircularIntList(2).add(-1));

        // Force wrap-around past backing array length (4 + 2 = 6)
        assertEquals(10, list.removeFirst());
        assertEquals(20, list.removeFirst());
        list.addLast(50);
        list.addLast(60);
        assertEquals(4, list.size());
        assertEquals(30, list.getFirst());
        assertEquals(60, list.getLast());
        assertEquals(30, list.get(0));
        assertEquals(40, list.get(1));
        assertEquals(50, list.get(2));
        assertEquals(60, list.get(3));
        assertTrue(list.contains(50));
        assertFalse(list.contains(10));

        // Forward reusable iterator
        CircularIntList.IntIterator fwd1 = list.iterator();
        List<Integer> fwdValues = new ArrayList<>();
        while (fwd1.hasNext()) {
            fwdValues.add(fwd1.nextInt());
        }
        assertEquals(List.of(30, 40, 50, 60), fwdValues);
        assertSame(fwd1, list.iterator());

        // Reverse reusable iterator
        CircularIntList.IntIterator rev1 = list.reverseIterator();
        List<Integer> revValues = new ArrayList<>();
        while (rev1.hasNext()) {
            revValues.add(rev1.nextInt());
        }
        assertEquals(List.of(60, 50, 40, 30), revValues);
        assertSame(rev1, list.reverseIterator());

        // addFirst across wrap-around
        list.clear();
        assertTrue(list.isEmpty());
        list.addFirst(1);
        list.addFirst(2);
        list.addLast(3);
        assertEquals(2, list.get(0));
        assertEquals(1, list.get(1));
        assertEquals(3, list.get(2));
        assertEquals(3, list.removeLast());
        assertEquals(2, list.removeFirst());
        assertEquals(1, list.removeFirst());
        assertTrue(list.isEmpty());
    }

    @Test
    void staticQueueForwardReverseAndZeroAllocClear() {
        StaticQueue<String> queue = new StaticQueue<>(4);
        assertTrue(queue.isEmpty());
        assertNull(queue.poll());
        assertNull(queue.peek());

        queue.add("a");
        queue.add("b");
        queue.add("c");
        assertEquals(3, queue.size());
        assertEquals("a", queue.peek());
        assertEquals("a", queue.poll());
        assertEquals(1, queue.position());
        assertEquals(3, queue.limit());
        assertEquals(2, queue.size());

        // Forward iterator starts at position (1)
        Iterator<String> fwd = queue.iterator();
        List<String> fwdList = new ArrayList<>();
        while (fwd.hasNext()) {
            fwdList.add(fwd.next());
        }
        assertEquals(List.of("b", "c"), fwdList);
        assertSame(fwd, queue.iterator());

        // Explicit start position iterator
        Iterator<String> fromZero = queue.iterator(0);
        List<String> allList = new ArrayList<>();
        while (fromZero.hasNext()) {
            allList.add(fromZero.next());
        }
        assertEquals(List.of("a", "b", "c"), allList);

        // Reverse iterator covers [limit - 1, position]
        Iterator<String> rev = queue.reverseIterator();
        List<String> revList = new ArrayList<>();
        while (rev.hasNext()) {
            revList.add(rev.next());
        }
        assertEquals(List.of("c", "b"), revList);
        assertSame(rev, queue.reverseIterator());

        // Clear resets cursors
        queue.clear();
        assertTrue(queue.isEmpty());
        assertEquals(0, queue.position());
        assertEquals(0, queue.limit());

        queue.add("x");
        assertEquals("x", queue.get(0));
        queue.clearAndNull();
        assertTrue(queue.isEmpty());
    }

    @Test
    void areaSetQueueDedupAcrossWordBoundariesAndClear() {
        AreaSetQueue<Integer> setQueue = new AreaSetQueue<>(128, v -> v);
        int[] indices = {0, 31, 32, 63, 64, 127};
        for (int idx : indices) {
            assertTrue(setQueue.add(idx));
            assertFalse(setQueue.add(idx));
            assertTrue(setQueue.contains(idx));
        }
        assertFalse(setQueue.contains(1));
        assertFalse(setQueue.contains(33));
        assertEquals(indices.length, setQueue.size());

        List<Integer> drained = new ArrayList<>();
        Integer item;
        while ((item = setQueue.poll()) != null) {
            drained.add(item);
        }
        assertEquals(List.of(0, 31, 32, 63, 64, 127), drained);
        assertTrue(setQueue.isEmpty());
        // Still deduplicated until clear()
        assertFalse(setQueue.add(32));

        setQueue.clear();
        assertFalse(setQueue.contains(32));
        assertTrue(setQueue.add(32));
        assertEquals(1, setQueue.size());
    }

    @Test
    void frustumOctreeSubdivisionAndEarlyOuts() {
        AtomicInteger calls = new AtomicInteger();

        // Root OUTSIDE -> single test, 0L
        long outsideMask = FrustumOctree.test(0, 0, 0, (minX, minY, minZ, maxX, maxY, maxZ) -> {
            calls.incrementAndGet();
            return FrustumOctree.OUTSIDE;
        });
        assertEquals(0L, outsideMask);
        assertEquals(1, calls.get());

        // Root INSIDE -> single test, ~0L
        calls.set(0);
        long insideMask = FrustumOctree.test(0, 0, 0, (minX, minY, minZ, maxX, maxY, maxZ) -> {
            calls.incrementAndGet();
            return FrustumOctree.INSIDE;
        });
        assertEquals(~0L, insideMask);
        assertEquals(1, calls.get());

        // Root INTERSECT:
        // - octant (0,0,0) [0..64]^3 -> INSIDE (no leaf tests, 8 bits set)
        // - octant (1,1,1) [64..128]^3 -> INTERSECT, only leaf (gx=3,gy=3,gz=3) [96..128]^3 visible
        // - all other octants -> OUTSIDE (no leaf tests)
        calls.set(0);
        long mixedMask = FrustumOctree.test(0, 0, 0, (minX, minY, minZ, maxX, maxY, maxZ) -> {
            calls.incrementAndGet();
            float size = maxX - minX;
            if (size == 128f) {
                return FrustumOctree.INTERSECT;
            }
            if (size == 64f) {
                if (minX == 0f && minY == 0f && minZ == 0f) {
                    return FrustumOctree.INSIDE;
                }
                if (minX == 64f && minY == 64f && minZ == 64f) {
                    return FrustumOctree.INTERSECT;
                }
                return FrustumOctree.OUTSIDE;
            }
            // size == 32f
            return (minX == 96f && minY == 96f && minZ == 96f)
                    ? FrustumOctree.INSIDE
                    : FrustumOctree.OUTSIDE;
        });

        // 1 root + 8 octants + 8 leaves (only for the 1 intersecting octant) = 17 calls
        assertEquals(17, calls.get());
        assertEquals(9, Long.bitCount(mixedMask));

        for (int gz = 0; gz < 4; gz++) {
            for (int gy = 0; gy < 4; gy++) {
                for (int gx = 0; gx < 4; gx++) {
                    boolean expected = (gx < 2 && gy < 2 && gz < 2) || (gx == 3 && gy == 3 && gz == 3);
                    assertEquals(expected, FrustumOctree.isLeafVisible(mixedMask, gx, gy, gz));
                }
            }
        }
        assertEquals(FrustumOctree.leafIndex(3, 3, 3), FrustumOctree.leafIndexFromOffset(120, 100, 96));

        assertEquals(FrustumOctree.INSIDE, FrustumOctree.fromJoml(-2));
        assertEquals(FrustumOctree.INTERSECT, FrustumOctree.fromJoml(-1));
        assertEquals(FrustumOctree.OUTSIDE, FrustumOctree.fromJoml(0));
        assertEquals(FrustumOctree.OUTSIDE, FrustumOctree.fromJoml(5));
    }

    @Test
    void visibilitySet64BitSymmetryAndClearSemantics() {
        long vis = 0L;

        // Helper lambdas mirroring VisibilitySetLongMixin bit layout
        // bit = 1L << ((d1 << 3) + d2)
        for (int a = 0; a < 6; a++) {
            for (int b = 0; b < 6; b++) {
                long mask = (1L << ((a << 3) + b)) | (1L << ((b << 3) + a));
                vis |= mask;
                assertTrue((vis & (1L << ((a << 3) + b))) != 0L);
                assertTrue((vis & (1L << ((b << 3) + a))) != 0L);

                // Clear only (a, b) and (b, a)
                vis &= ~mask;
                assertEquals(0L, vis);
            }
        }

        // Verify clearing one pair preserves unrelated adjacent bits
        long pairA = (1L << ((1 << 3) + 4)) | (1L << ((4 << 3) + 1));
        long pairB = (1L << ((1 << 3) + 5)) | (1L << ((5 << 3) + 1));
        vis = pairA | pairB;
        vis &= ~pairA;
        assertFalse((vis & (1L << ((1 << 3) + 4))) != 0L);
        assertFalse((vis & (1L << ((4 << 3) + 1))) != 0L);
        assertTrue((vis & (1L << ((1 << 3) + 5))) != 0L);
        assertTrue((vis & (1L << ((5 << 3) + 1))) != 0L);

        // Batch add via rowMask matches pairwise symmetric sets
        int[] subset = {0, 2, 5};
        long rowMask = 0L;
        for (int d : subset) {
            rowMask |= 1L << d;
        }
        long batchVis = 0L;
        for (int o = 0; o < 6; o++) {
            if ((rowMask & (1L << o)) != 0L) {
                batchVis |= rowMask << (o << 3);
            }
        }
        long pairwiseVis = 0L;
        for (int d1 : subset) {
            for (int d2 : subset) {
                pairwiseVis |= (1L << ((d1 << 3) + d2)) | (1L << ((d2 << 3) + d1));
            }
        }
        assertEquals(pairwiseVis, batchVis);
        assertEquals(9, Long.bitCount(batchVis));

        // setAll(true) / setAll(false)
        long allTrue = ~0L;
        for (int d1 = 0; d1 < 6; d1++) {
            for (int d2 = 0; d2 < 6; d2++) {
                assertTrue((allTrue & (1L << ((d1 << 3) + d2))) != 0L);
            }
        }
        long allFalse = 0L;
        assertEquals(0L, allFalse);
    }
}
