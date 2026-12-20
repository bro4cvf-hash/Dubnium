package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import com.xgdt.dx12.cull.UberAllocCache;
import java.util.Map;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Eliminates {@code HashMap.getNode} in {@link UberGpuBuffer#getAllocation}
 * for {@code CompiledSectionMesh} keys via an O(1) direct duck-field cache
 * with exact invalidation on {@code freeAllocation}, {@code uploadStagedAllocations},
 * and {@code close}.
 */
@Mixin(value = UberGpuBuffer.class, remap = false)
public abstract class UberGpuBufferFastMixin<T> implements UberAllocCache.BufferHandle {
    @Shadow
    @Final
    private Map<T, TlsfAllocator.Allocation> allocationMap;

    @Unique
    private int dx12_slot = -1;

    @Unique
    private int dx12_bufId = UberAllocCache.nextBufId();

    @Override
    @Unique
    public int dx12_getSlot() {
        return this.dx12_slot;
    }

    @Override
    @Unique
    public void dx12_setSlot(int slot) {
        if (this.dx12_slot != slot) {
            this.dx12_slot = slot;
            this.dx12_bufId = UberAllocCache.nextBufId();
        }
    }

    @Override
    @Unique
    public int dx12_getBufId() {
        return this.dx12_bufId;
    }

    @Inject(method = "getAllocation", at = @At("HEAD"), cancellable = true)
    private void dx12_getAllocationFast(T key, CallbackInfoReturnable<TlsfAllocator.Allocation> cir) {
        final int slot = this.dx12_slot;
        if (slot >= 0 && key instanceof UberAllocCache.Holder holder) {
            final int bufId = this.dx12_bufId;
            TlsfAllocator.Allocation alloc = holder.dx12_getAlloc(slot, bufId);
            if (alloc != null) {
                cir.setReturnValue(alloc);
                return;
            }
            alloc = this.allocationMap.get(key);
            if (alloc != null) {
                holder.dx12_setAlloc(slot, bufId, alloc);
            }
            cir.setReturnValue(alloc);
        }
    }

    @Redirect(
            method = "uploadStagedAllocations",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object dx12_putAllocationCached(Map<Object, Object> map, Object key, Object value) {
        final int slot = this.dx12_slot;
        if (slot >= 0 && key instanceof UberAllocCache.Holder holder) {
            holder.dx12_setAlloc(slot, this.dx12_bufId, (TlsfAllocator.Allocation) value);
        }
        return map.put(key, value);
    }

    @Inject(method = "freeAllocation", at = @At("HEAD"))
    private void dx12_freeAllocationInvalidate(T key, CallbackInfo ci) {
        final int slot = this.dx12_slot;
        if (slot >= 0 && key instanceof UberAllocCache.Holder holder) {
            holder.dx12_clearAlloc(slot);
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void dx12_closeInvalidate(CallbackInfo ci) {
        this.dx12_bufId = UberAllocCache.nextBufId();
    }
}
