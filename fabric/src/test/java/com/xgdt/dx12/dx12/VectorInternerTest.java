package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class VectorInternerTest {

    @BeforeEach
    void setUp() {
        VectorInterner.clear();
    }

    @Test
    void internsEqualVectorsAndHandlesNull() {
        assertNull(VectorInterner.intern(null));

        Vector3fc a = VectorInterner.intern(new Vector3f(0.0f, 8.0f, 16.0f));
        Vector3fc b = VectorInterner.intern(new Vector3f(0.0f, 8.0f, 16.0f));
        Vector3fc c = VectorInterner.intern(new Vector3f(1.0f, 8.0f, 16.0f));

        assertSame(a, b);
        assertNotSame(a, c);
        assertEquals(2, VectorInterner.size());
    }

    @Test
    void isolatesCachedInstanceFromCallerMutation() {
        Vector3f input = new Vector3f(2.0f, 4.0f, 6.0f);
        Vector3fc interned = VectorInterner.intern(input);
        input.set(9.0f, 9.0f, 9.0f);

        assertEquals(2.0f, interned.x());
        assertEquals(4.0f, interned.y());
        assertEquals(6.0f, interned.z());
    }

    @Test
    void distinguishesPositiveAndNegativeZero() {
        Vector3fc pos = VectorInterner.intern(new Vector3f(+0.0f, +0.0f, +0.0f));
        Vector3fc neg = VectorInterner.intern(new Vector3f(-0.0f, +0.0f, +0.0f));

        assertNotSame(pos, neg);
        assertEquals(Float.floatToRawIntBits(+0.0f), Float.floatToRawIntBits(pos.x()));
        assertEquals(Float.floatToRawIntBits(-0.0f), Float.floatToRawIntBits(neg.x()));
        assertSame(pos, VectorInterner.intern(new Vector3f(+0.0f, +0.0f, +0.0f)));
        assertSame(neg, VectorInterner.intern(new Vector3f(-0.0f, +0.0f, +0.0f)));
        assertEquals(2, VectorInterner.size());
    }

    @Test
    void clearRemovesCachedEntries() {
        Vector3fc first = VectorInterner.intern(new Vector3f(4.0f, 5.0f, 6.0f));
        assertEquals(1, VectorInterner.size());

        VectorInterner.clear();
        assertEquals(0, VectorInterner.size());

        Vector3fc second = VectorInterner.intern(new Vector3f(4.0f, 5.0f, 6.0f));
        assertNotSame(first, second);
        assertEquals(1, VectorInterner.size());
    }

    @Test
    void concurrentInterningReturnsCanonicalInstances() throws Exception {
        final int threads = 8;
        final int keys = 64;
        final int rounds = 200;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Vector3fc[]>> futures = new ArrayList<>(threads);
        try {
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    Vector3fc[] seen = new Vector3fc[keys];
                    start.await();
                    for (int r = 0; r < rounds; r++) {
                        for (int k = 0; k < keys; k++) {
                            Vector3fc v = VectorInterner.intern(new Vector3f(k, k + 0.5f, 16.0f - k));
                            if (seen[k] == null) {
                                seen[k] = v;
                            } else {
                                assertSame(seen[k], v);
                            }
                        }
                    }
                    return seen;
                }));
            }
            start.countDown();

            Vector3fc[] baseline = futures.get(0).get();
            for (int t = 1; t < threads; t++) {
                Vector3fc[] other = futures.get(t).get();
                for (int k = 0; k < keys; k++) {
                    assertSame(baseline[k], other[k]);
                }
            }
            assertEquals(keys, VectorInterner.size());
        } finally {
            pool.shutdownNow();
        }
    }
}
