// Low-level resource, descriptor, free-list, and staging helpers for dx12_gpu_items.

#include "dx12_gpu_items_internal.h"

#include "dx12_device.h"

namespace dx12mc::gpu_items {

void setErr(const std::string& msg) {
    gState.lastError = msg;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index) {
    return gpu_d3d::bindlessCpu(scene::kBindlessItemsBase + index);
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    return gpu_d3d::bindlessGpu(scene::kBindlessItemsBase + index);
}

bool ensureItemsHeapBound(CommandContext* ctx) {
    ID3D12DescriptorHeap* bh = scene::getBindlessHeap();
    if (!bh) return false;
    bindSingleDescHeap(ctx, bh, false);
    return true;
}

UINT batchDescBase(UINT slot, UINT batchIdx) {
    return ((slot % kFrameSlots) * kMaxBatchesPerFrame + (batchIdx % kMaxBatchesPerFrame)) * kDescStride;
}

// ---------------------------------------------------------------------------
// Free-list Arena Allocator Helpers (standalone fallback when not sharing arena)
// ---------------------------------------------------------------------------

void reclaimRangeFreesLocked(std::vector<FreeBlock>& freeList,
                             std::vector<DeferredRangeFree>& deferred,
                             uint32_t& usedCount,
                             uint64_t completed) {
    if (deferred.empty()) return;
    size_t write = 0;
    bool reclaimedAny = false;
    for (size_t i = 0; i < deferred.size(); ++i) {
        const DeferredRangeFree& df = deferred[i];
        if (completed >= df.fenceValue) {
            freeList.push_back({ df.offset, df.count });
            usedCount = (usedCount >= df.count) ? (usedCount - df.count) : 0u;
            reclaimedAny = true;
        } else {
            deferred[write++] = df;
        }
    }
    deferred.resize(write);
    if (reclaimedAny) {
        gpu_common::coalesceFreeList(freeList);
    }
}

void reclaimDeferredFreesLocked() {
    if (gState.vertDeferredFrees.empty() && gState.idxDeferredFrees.empty()) return;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    reclaimRangeFreesLocked(gState.vertFreeList, gState.vertDeferredFrees, gState.usedVerts, completed);
    reclaimRangeFreesLocked(gState.idxFreeList, gState.idxDeferredFrees, gState.usedIndices, completed);
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
                      ID3D12Resource*& outRes, uint64_t& outOffset) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    std::string err;
    const UINT slot = gState.frameSlot % kFrameSlots;
    const bool ok = gState.staging.stage(
        dc.device.Get(), slot, kStagingSlotBytes,
        data, size, align,
        "gpu_items_staging", "gpu_items_overflow",
        outRes, outOffset, &err);
    if (!ok && !err.empty()) {
        setErr(err);
    }
    return ok;
}

}  // namespace dx12mc::gpu_items
