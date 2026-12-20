package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.xgdt.dx12.dx12.PerfClock;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SubmitPosePoolTest {

    @BeforeEach
    void setUp() {
        PerfClock.resetForTest();
    }

    @Test
    void rejectsNonPositiveCapacityAndNullFactory() {
        assertThrows(IllegalArgumentException.class, () -> new SubmitPosePool.SlotPool<>(0, Object::new));
        assertThrows(IllegalArgumentException.class, () -> new SubmitPosePool.SlotPool<>(-4, Object::new));
        assertThrows(NullPointerException.class, () -> new SubmitPosePool.SlotPool<>(4, null));
    }

    @Test
    void lazilyAllocatesAndExhaustsAtCapacity() {
        AtomicInteger created = new AtomicInteger();
        SubmitPosePool.SlotPool<Object> pool = new SubmitPosePool.SlotPool<>(3, () -> {
            created.incrementAndGet();
            return new Object();
        });

        assertEquals(3, pool.capacity());
        assertEquals(0, pool.used());
        assertEquals(0, created.get());

        Object s0 = pool.borrow();
        Object s1 = pool.borrow();
        Object s2 = pool.borrow();
        assertNotNull(s0);
        assertNotNull(s1);
        assertNotNull(s2);
        assertNotSame(s0, s1);
        assertNotSame(s1, s2);
        assertEquals(3, created.get());
        assertEquals(3, pool.used());

        assertNull(pool.borrow());
        assertEquals(3, created.get());
    }

    @Test
    void recycleReusesExactSameSlotInstances() {
        AtomicInteger created = new AtomicInteger();
        SubmitPosePool.SlotPool<Object> pool = new SubmitPosePool.SlotPool<>(2, () -> {
            created.incrementAndGet();
            return new Object();
        });

        Object first0 = pool.borrow();
        Object first1 = pool.borrow();
        assertNull(pool.borrow());

        pool.recycle();
        assertEquals(0, pool.used());

        assertSame(first0, pool.borrow());
        assertSame(first1, pool.borrow());
        assertEquals(2, created.get());
    }

    @Test
    void frameAdvanceAutomaticallyResetsCursor() {
        AtomicInteger created = new AtomicInteger();
        SubmitPosePool.SlotPool<Object> pool = new SubmitPosePool.SlotPool<>(2, () -> {
            created.incrementAndGet();
            return new Object();
        });

        Object first0 = pool.borrow();
        Object first1 = pool.borrow();
        assertNull(pool.borrow());

        PerfClock.advanceFrame();
        assertEquals(0, pool.used());
        assertSame(first0, pool.borrow());
        assertSame(first1, pool.borrow());
        assertEquals(2, created.get());
    }
}
