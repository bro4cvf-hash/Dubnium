package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.xgdt.dx12.cull.UberAllocCache;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Adds 6 flat allocation cache slots (3 VB + 3 IB) directly onto
 * {@link CompiledSectionMesh} so {@code UberGpuBuffer.getAllocation(mesh)}
 * hits a single field read with zero hashing, zero {@code HashMap.Node},
 * and zero extra per-mesh heap allocation.
 */
@Mixin(value = CompiledSectionMesh.class, remap = false)
public abstract class CompiledSectionMeshDuckMixin implements UberAllocCache.Holder {
    @Unique private TlsfAllocator.Allocation dx12_vb0;
    @Unique private TlsfAllocator.Allocation dx12_vb1;
    @Unique private TlsfAllocator.Allocation dx12_vb2;
    @Unique private TlsfAllocator.Allocation dx12_ib0;
    @Unique private TlsfAllocator.Allocation dx12_ib1;
    @Unique private TlsfAllocator.Allocation dx12_ib2;

    @Unique private int dx12_vb0Id;
    @Unique private int dx12_vb1Id;
    @Unique private int dx12_vb2Id;
    @Unique private int dx12_ib0Id;
    @Unique private int dx12_ib1Id;
    @Unique private int dx12_ib2Id;

    @Override
    @Unique
    public TlsfAllocator.Allocation dx12_getAlloc(int slot, int bufId) {
        return switch (slot) {
            case 0 -> this.dx12_vb0Id == bufId ? this.dx12_vb0 : null;
            case 1 -> this.dx12_vb1Id == bufId ? this.dx12_vb1 : null;
            case 2 -> this.dx12_vb2Id == bufId ? this.dx12_vb2 : null;
            case 3 -> this.dx12_ib0Id == bufId ? this.dx12_ib0 : null;
            case 4 -> this.dx12_ib1Id == bufId ? this.dx12_ib1 : null;
            case 5 -> this.dx12_ib2Id == bufId ? this.dx12_ib2 : null;
            default -> null;
        };
    }

    @Override
    @Unique
    public void dx12_setAlloc(int slot, int bufId, TlsfAllocator.Allocation alloc) {
        switch (slot) {
            case 0 -> { this.dx12_vb0 = alloc; this.dx12_vb0Id = bufId; }
            case 1 -> { this.dx12_vb1 = alloc; this.dx12_vb1Id = bufId; }
            case 2 -> { this.dx12_vb2 = alloc; this.dx12_vb2Id = bufId; }
            case 3 -> { this.dx12_ib0 = alloc; this.dx12_ib0Id = bufId; }
            case 4 -> { this.dx12_ib1 = alloc; this.dx12_ib1Id = bufId; }
            case 5 -> { this.dx12_ib2 = alloc; this.dx12_ib2Id = bufId; }
            default -> {}
        }
    }

    @Override
    @Unique
    public void dx12_clearAlloc(int slot) {
        switch (slot) {
            case 0 -> { this.dx12_vb0 = null; this.dx12_vb0Id = 0; }
            case 1 -> { this.dx12_vb1 = null; this.dx12_vb1Id = 0; }
            case 2 -> { this.dx12_vb2 = null; this.dx12_vb2Id = 0; }
            case 3 -> { this.dx12_ib0 = null; this.dx12_ib0Id = 0; }
            case 4 -> { this.dx12_ib1 = null; this.dx12_ib1Id = 0; }
            case 5 -> { this.dx12_ib2 = null; this.dx12_ib2Id = 0; }
            default -> {}
        }
    }
}
