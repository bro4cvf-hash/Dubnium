// Low-level resource, descriptor, free-list, and staging helpers for dx12_gpu_items.

#include "dx12_gpu_items_internal.h"

#include "dx12_device.h"
#include "dx12_pso_cache.h"

#include <d3dcompiler.h>

#include <algorithm>
#include <cmath>
#include <cstring>

namespace dx12mc::gpu_items {

void setErr(const std::string& msg) {
    gState.lastError = msg;
}

uint64_t alignUp(uint64_t v, uint64_t a) {
    return (v + (a - 1)) & ~(a - 1);
}

void normalizeVec3(float v[3]) {
    float lenSq = v[0] * v[0] + v[1] * v[1] + v[2] * v[2];
    if (lenSq > 1e-8f) {
        float invLen = 1.0f / std::sqrt(lenSq);
        v[0] *= invLen;
        v[1] *= invLen;
        v[2] *= invLen;
    } else {
        v[0] = 0.0f;
        v[1] = 1.0f;
        v[2] = 0.0f;
    }
}

ComPtr<ID3D12Resource> createBuffer(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
                                    UINT64 byteSize, D3D12_RESOURCE_STATES initState) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heapType;

    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = byteSize;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;

    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            initState, nullptr, IID_PPV_ARGS(&res)))) {
        return nullptr;
    }
    return res;
}

ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
                               const char* label) {
    ComPtr<ID3DBlob> blob;
    ComPtr<ID3DBlob> errBlob;
    UINT flags = D3DCOMPILE_OPTIMIZATION_LEVEL3;
    HRESULT hr = psocache::compileShaderCached(src, std::strlen(src), label, nullptr, nullptr,
        entry, target, flags, 0, &blob, &errBlob);
    if (FAILED(hr)) {
        std::string msg = std::string("D3DCompile failed (") + label + "): ";
        if (errBlob && errBlob->GetBufferPointer()) {
            msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        setErr(msg);
        return nullptr;
    }
    return blob;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index) {
    D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
    h.ptr += static_cast<SIZE_T>(scene::kBindlessItemsBase + index) * scene::getSrvDescSize();
    return h;
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
    h.ptr += static_cast<UINT64>(scene::kBindlessItemsBase + index) * scene::getSrvDescSize();
    return h;
}

bool ensureItemsHeapBound(CommandContext* ctx) {
    ID3D12DescriptorHeap* bh = scene::getBindlessHeap();
    if (!bh) return false;
    ID3D12DescriptorHeap* heaps[] = { bh };
    ctx->commandList->SetDescriptorHeaps(1, heaps);
    ctx->drawHeapBound = false;
    return true;
}

UINT batchDescBase(UINT slot, UINT batchIdx) {
    return ((slot % kFrameSlots) * kMaxBatchesPerFrame + (batchIdx % kMaxBatchesPerFrame)) * kDescStride;
}

void ensureWhiteTexUploadedLocked(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) return;
    scene::ensureWhiteTexUploaded(ctx->commandList);
}

// ---------------------------------------------------------------------------
// Free-list Arena Allocator Helpers (matches dx12_gpu_entities pattern)
// ---------------------------------------------------------------------------

void coalesceFreeList(std::vector<FreeBlock>& list) {
    if (list.size() <= 1) return;
    std::sort(list.begin(), list.end(),
        [](const FreeBlock& a, const FreeBlock& b) { return a.offset < b.offset; });
    size_t out = 0;
    for (size_t i = 0; i < list.size(); ++i) {
        if (out > 0 && list[out - 1].offset + list[out - 1].count == list[i].offset) {
            list[out - 1].count += list[i].count;
        } else {
            list[out++] = list[i];
        }
    }
    list.resize(out);
}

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
        coalesceFreeList(freeList);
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

bool allocFromFreeList(std::vector<FreeBlock>& list, uint32_t count,
                       uint32_t& usedCount, uint32_t* outOffset) {
    if (count == 0) {
        *outOffset = 0;
        return true;
    }
    for (size_t i = 0; i < list.size(); ++i) {
        if (list[i].count >= count) {
            *outOffset = list[i].offset;
            list[i].offset += count;
            list[i].count -= count;
            if (list[i].count == 0) {
                list.erase(list.begin() + static_cast<ptrdiff_t>(i));
            }
            usedCount += count;
            return true;
        }
    }
    return false;
}

bool ensureStagingSlotAllocatedLocked(UINT slot) {
    if (slot >= kFrameSlots) return false;
    if (gState.stagingRing[slot] && gState.stagingPtr[slot]) return true;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    gState.stagingRing[slot] = createBuffer(dc.device.Get(), D3D12_HEAP_TYPE_UPLOAD,
        kStagingSlotBytes, D3D12_RESOURCE_STATE_GENERIC_READ);
    if (!gState.stagingRing[slot]) return false;
    void* stgMapped = nullptr;
    D3D12_RANGE zeroRange{ 0, 0 };
    if (FAILED(gState.stagingRing[slot]->Map(0, &zeroRange, &stgMapped)) || !stgMapped) {
        gState.stagingRing[slot].Reset();
        gState.stagingPtr[slot] = nullptr;
        setErr("Failed to map gpu_items staging upload buffer");
        return false;
    }
    gState.stagingPtr[slot] = static_cast<uint8_t*>(stgMapped);
    gState.stagingCursor[slot] = 0;
    return true;
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
                      ID3D12Resource*& outRes, uint64_t& outOffset) {
    if (!data || size == 0) return false;
    UINT slot = gState.frameSlot % kFrameSlots;
    if (size <= kStagingSlotBytes && !gState.stagingPtr[slot]) {
        ensureStagingSlotAllocatedLocked(slot);
    }
    uint64_t aligned = alignUp(gState.stagingCursor[slot], align);

    if (aligned + size <= kStagingSlotBytes && gState.stagingPtr[slot]) {
        std::memcpy(gState.stagingPtr[slot] + aligned, data, size);
        gState.stagingCursor[slot] = aligned + size;
        outRes = gState.stagingRing[slot].Get();
        outOffset = aligned;
        return true;
    }

    // Overflow upload buffer: reuse best-fit pooled buffer before allocating
    uint64_t allocSize = alignUp(static_cast<uint64_t>(size), 65536);
    size_t bestIdx = SIZE_MAX;
    uint64_t bestSize = UINT64_MAX;
    for (size_t i = 0; i < gState.overflowPool.size(); ++i) {
        const auto& cand = gState.overflowPool[i];
        if (cand.res && cand.mapped && cand.size >= allocSize && cand.size < bestSize) {
            bestIdx = i;
            bestSize = cand.size;
        }
    }
    if (bestIdx != SIZE_MAX) {
        OverflowBuffer reused = std::move(gState.overflowPool[bestIdx]);
        if (bestIdx + 1 < gState.overflowPool.size()) {
            gState.overflowPool[bestIdx] = std::move(gState.overflowPool.back());
        }
        gState.overflowPool.pop_back();
        gState.overflowPoolBytes -= reused.size;
        std::memcpy(reused.mapped, data, size);
        outRes = reused.res.Get();
        outOffset = 0;
        gState.overflow[slot].push_back(std::move(reused));
        return true;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    ComPtr<ID3D12Resource> ob = createBuffer(dc.device.Get(), D3D12_HEAP_TYPE_UPLOAD,
        allocSize, D3D12_RESOURCE_STATE_GENERIC_READ);
    if (!ob) return false;
    void* mapped = nullptr;
    D3D12_RANGE zero{ 0, 0 };
    if (FAILED(ob->Map(0, &zero, &mapped)) || !mapped) return false;
    std::memcpy(mapped, data, size);
    outRes = ob.Get();
    outOffset = 0;
    gState.overflow[slot].push_back({ std::move(ob), mapped, allocSize });
    return true;
}

}  // namespace dx12mc::gpu_items
