package com.xgdt.dx12.cull;

import com.mojang.blaze3d.vertex.TlsfAllocator;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-hash O(1) allocation cache bridge between {@code UberGpuBuffer} and
 * {@code CompiledSectionMesh}.
 *
 * <p>Chunk section meshes are stored in 6 {@code UberGpuBuffer} instances
 * (3 layers: SOLID=0, CUTOUT=1, TRANSLUCENT=2; VB slots 0..2, IB slots 3..5).
 * Each {@code UberGpuBuffer} gets a globally unique monotonic {@code bufId}
 * (bumped on {@code close()}). Each {@code CompiledSectionMesh} stores the
 * cached {@link TlsfAllocator.Allocation} and owning {@code bufId} in flat
 * fields (zero extra heap allocations, zero {@code HashMap.getNode}, zero
 * {@code hashCode}/{@code equals}).
 */
public final class UberAllocCache {
    public static final int LAYER_COUNT = 3;
    public static final int IB_SLOT_OFFSET = 3;
    public static final int MAX_SLOTS = 6;

    private static final AtomicInteger NEXT_BUF_ID = new AtomicInteger(1);

    private UberAllocCache() {
    }

    /** Returns a fresh globally unique non-zero buffer generation ID. */
    public static int nextBufId() {
        int id = NEXT_BUF_ID.getAndIncrement();
        if (id == 0) {
            id = NEXT_BUF_ID.getAndIncrement();
        }
        return id;
    }

    /** Duck interface implemented by {@code CompiledSectionMesh}. */
    public interface Holder {
        TlsfAllocator.Allocation dx12_getAlloc(int slot, int bufId);

        void dx12_setAlloc(int slot, int bufId, TlsfAllocator.Allocation alloc);

        void dx12_clearAlloc(int slot);
    }

    /** Duck interface implemented by {@code UberGpuBuffer}. */
    public interface BufferHandle {
        int dx12_getSlot();

        void dx12_setSlot(int slot);

        int dx12_getBufId();
    }
}
