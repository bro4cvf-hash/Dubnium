package com.xgdt.dx12.dx12;

import java.util.ArrayList;

/**
 * Thread-local ring pool of pre-sized {@link ArrayList} instances for
 * {@code RenderPassDescriptor.colorAttachments}.
 *
 * <p>Eliminates per-pass {@code ArrayList} + backing {@code Object[]} allocation
 * while keeping each descriptor isolated across up to {@value #RING_SIZE}
 * simultaneously live descriptors on the same thread.
 */
public final class RenderPassDescriptorListPool {

    public static final int RING_SIZE = 32;
    private static final int INITIAL_CAPACITY = 2;

    private static final ThreadLocal<Ring> LOCAL = ThreadLocal.withInitial(Ring::new);

    private static final class Ring {
        private final ArrayList<?>[] lists = new ArrayList<?>[RING_SIZE];
        private int cursor;

        Ring() {
            for (int i = 0; i < RING_SIZE; i++) {
                this.lists[i] = new ArrayList<>(INITIAL_CAPACITY);
            }
        }

        ArrayList<?> next() {
            ArrayList<?> list = this.lists[this.cursor];
            this.cursor = (this.cursor + 1) & (RING_SIZE - 1);
            list.clear();
            return list;
        }
    }

    private RenderPassDescriptorListPool() {
    }

    public static ArrayList<?> acquire() {
        return LOCAL.get().next();
    }
}
