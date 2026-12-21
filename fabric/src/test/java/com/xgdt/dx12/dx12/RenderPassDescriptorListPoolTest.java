package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class RenderPassDescriptorListPoolTest {

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void reusesAndClearsAfterRingWraparound() {
        ArrayList[] captured = new ArrayList[RenderPassDescriptorListPool.RING_SIZE];
        for (int i = 0; i < RenderPassDescriptorListPool.RING_SIZE; i++) {
            ArrayList list = RenderPassDescriptorListPool.acquire();
            assertTrue(list.isEmpty());
            list.add("item-" + i);
            captured[i] = list;
        }
        // Every slot inside the ring window is distinct.
        for (int i = 0; i < RenderPassDescriptorListPool.RING_SIZE; i++) {
            for (int j = i + 1; j < RenderPassDescriptorListPool.RING_SIZE; j++) {
                assertNotSame(captured[i], captured[j]);
            }
        }
        // After wrapping around, the list is reused and cleared.
        ArrayList wrapped = RenderPassDescriptorListPool.acquire();
        assertSame(captured[0], wrapped);
        assertEquals(0, wrapped.size());
    }

    @Test
    void isolatesListsPerThread() throws InterruptedException {
        ArrayList<?> mainList = RenderPassDescriptorListPool.acquire();
        AtomicReference<ArrayList<?>> otherRef = new AtomicReference<>();
        Thread t = new Thread(() -> otherRef.set(RenderPassDescriptorListPool.acquire()));
        t.start();
        t.join(5000L);
        assertNotSame(mainList, otherRef.get());
    }
}
