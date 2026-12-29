// Helpers, descriptor indexing, and free-list allocators for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"

#include "dx12_device.h"
#include "dx12_pso_cache.h"

#include <d3dcompiler.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

namespace dx12mc::gpu_entities {

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

void setErr(const std::string& msg) {
    gState.lastError = msg;
    dbgLog("[gpu_entities] %s", msg.c_str());
}

uint64_t alignUp(uint64_t v, uint64_t a) {
    return (v + (a - 1)) & ~(a - 1);
}

ComPtr<ID3D12Resource> createBufferRes(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initState,
    const char* name) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heapType;
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = sizeBytes;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = flags;
    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            initState, nullptr, IID_PPV_ARGS(&res)))) {
        setErr(std::string("CreateCommittedResource failed: ") + name);
        return nullptr;
    }
    return res;
}

ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label, const D3D_SHADER_MACRO* defines) {
    ComPtr<ID3DBlob> blob;
    ComPtr<ID3DBlob> errBlob;
    UINT flags = D3DCOMPILE_OPTIMIZATION_LEVEL3;
    HRESULT hr = psocache::compileShaderCached(src, std::strlen(src), label, defines, nullptr,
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

void syncCommandListGeneration(CommandContext* ctx) {
    if (!ctx) return;
    if (gState.lastCmdCtx != ctx ||
        gState.lastCmdFence != ctx->fenceValue ||
        gState.lastCmdSlot != ctx->currentListSlot) {
        gState.lastCmdCtx = ctx;
        gState.lastCmdFence = ctx->fenceValue;
        gState.lastCmdSlot = ctx->currentListSlot;
        gState.vertexState = D3D12_RESOURCE_STATE_COMMON;
        gState.indexState = D3D12_RESOURCE_STATE_COMMON;
        gState.meshState = D3D12_RESOURCE_STATE_COMMON;
        gState.spriteState = D3D12_RESOURCE_STATE_COMMON;
        gState.whiteTexState = D3D12_RESOURCE_STATE_COMMON;
        gState.shadowIdxState = D3D12_RESOURCE_STATE_COMMON;

        UINT slot = ctx->currentListSlot % kFrameSlots;
        gState.partInstanceCursor[slot] = 0;
        gState.shadowInstanceCursor[slot] = 0;
        gState.indirectArgCursor[slot] = 0;
        gState.frameUniformCursor[slot] = 0;
        gState.activeFrameCbvSlot[slot] = 0;
        gState.frameDescCursor[slot] = 0;
    }
}

void transitionRes(ID3D12GraphicsCommandList* list, ID3D12Resource* res,
    D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
    if (!res || cur == dst) return;
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = cur;
    b.Transition.StateAfter = dst;
    list->ResourceBarrier(1, &b);
    cur = dst;
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
        const UINT slot = (index < kBindlessSkinCount)
            ? (scene::kBindlessEntitiesBase + index)
            : (scene::kBindlessEntitiesFrameBase + (index - kBindlessSkinCount));
        h.ptr += static_cast<SIZE_T>(slot) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-entities] descCpu called without scene bindlessHeap\n");
    }
    return {};
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    if (gState.useBindlessHeap) {
        D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
        const UINT slot = (index < kBindlessSkinCount)
            ? (scene::kBindlessEntitiesBase + index)
            : (scene::kBindlessEntitiesFrameBase + (index - kBindlessSkinCount));
        h.ptr += static_cast<UINT64>(slot) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-entities] descGpu called without scene bindlessHeap\n");
    }
    return {};
}

bool ensureEntitiesHeapBound(CommandContext* ctx) {
    if (gState.useBindlessHeap) {
        ID3D12DescriptorHeap* bh = scene::getBindlessHeap();
        if (!bh) return false;
        bindSingleDescHeap(ctx, bh, false);
        return true;
    }
    return ensureDrawHeapBound(ctx);
}

UINT frameDescBase(UINT slot, UINT passIdx) {
    return kBindlessSkinCount +
        ((slot % kFrameSlots) * kMaxFramePasses + (passIdx % kMaxFramePasses)) * kFrameDescStride;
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

void markSlotUsed(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (slot < kFrameSlots) {
        gState.slotPendingFence[slot] = dc.queueFenceValue + 1;
    }
}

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
                             int& usedCount,
                             uint64_t completed) {
    if (deferred.empty()) return;
    size_t write = 0;
    bool reclaimedAny = false;
    for (size_t i = 0; i < deferred.size(); ++i) {
        const DeferredRangeFree& df = deferred[i];
        if (completed >= df.fenceValue) {
            freeList.push_back({ df.offset, df.count });
            usedCount -= df.count;
            if (usedCount < 0) usedCount = 0;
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
    if (gState.vertDeferredFrees.empty() && gState.idxDeferredFrees.empty() &&
        gState.deferredSkinFrees.empty()) {
        return;
    }
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence || !dc.device) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();

    reclaimRangeFreesLocked(gState.vertFreeList, gState.vertDeferredFrees, gState.usedVertices, completed);
    reclaimRangeFreesLocked(gState.idxFreeList, gState.idxDeferredFrees, gState.usedIndices, completed);

    if (!gState.deferredSkinFrees.empty()) {
        size_t write = 0;
        for (size_t i = 0; i < gState.deferredSkinFrees.size(); ++i) {
            const DeferredSkinFree& ds = gState.deferredSkinFrees[i];
            if (completed >= ds.fenceValue) {
                int slot = ds.slot;
                if (slot >= 0 && static_cast<size_t>(slot) < gState.skins.size()) {
                    // Restore valid 1x1 white fallback SRV so slot is never dangling/null.
                    dc.device->CreateShaderResourceView(gState.whiteTex.Get(),
                        &gState.whiteSrvDesc, descCpu(static_cast<UINT>(slot)));
                    gState.skins[slot] = SkinSlot{};
                    gState.skinFreeList.push_back(slot);
                }
            } else {
                gState.deferredSkinFrees[write++] = ds;
            }
        }
        gState.deferredSkinFrees.resize(write);
    }
}

int allocFromFreeList(std::vector<FreeBlock>& list, int count, int& usedCount) {
    if (count <= 0) return -1;
    for (size_t i = 0; i < list.size(); ++i) {
        if (list[i].count >= count) {
            int offset = list[i].offset;
            list[i].offset += count;
            list[i].count -= count;
            if (list[i].count == 0) {
                list.erase(list.begin() + static_cast<ptrdiff_t>(i));
            }
            usedCount += count;
            return offset;
        }
    }
    return -1;
}

bool renderPartsTier1IfNeeded(CommandContext* ctx, int passMode,
                              const GpuEntityPartInstance* instances, int instanceCount,
                              Dx12Object* lightmapView, bool hasDepth,
                              int width, int height) {
    if (!gState.tier1Mode.load(std::memory_order_relaxed)) return false;
    UINT maxSlots = kTier1SkinSlots;
    {
        std::lock_guard<std::mutex> lock(gState.mutex);
        if (!gState.ready || !gState.tier1Mode.load(std::memory_order_relaxed)) return false;
        maxSlots = gState.maxSkinSlots;
    }
    bool needsSplit = false;
    for (int i = 0; i < instanceCount; ++i) {
        if ((instances[i].skinFlagsBias & kSkinIndexMask) >= kTier1SkinSlots) { needsSplit = true; break; }
    }
    if (!needsSplit) return false;
    static bool sWarnedOob = false;
    std::vector<UINT> windows;
    for (int i = 0; i < instanceCount; ++i) {
        UINT raw = instances[i].skinFlagsBias & kSkinIndexMask;
        UINT win = (raw < maxSlots) ? (raw & ~(kTier1SkinSlots - 1u)) : 0u;
        if (raw >= maxSlots && !sWarnedOob) {
            sWarnedOob = true;
            std::fprintf(stderr, "[dx12-entities] Tier 1 skinIndex=%u >= maxSkinSlots=%u; clamping to white fallback\n", raw, maxSlots);
        }
        if (std::find(windows.begin(), windows.end(), win) == windows.end()) windows.push_back(win);
    }
    std::vector<GpuDynamicPartInstance> chunk;
    chunk.reserve(static_cast<size_t>(instanceCount));
    for (UINT win : windows) {
        chunk.clear();
        for (int i = 0; i < instanceCount; ++i) {
            UINT raw = instances[i].skinFlagsBias & kSkinIndexMask;
            UINT instWin = (raw < maxSlots) ? (raw & ~(kTier1SkinSlots - 1u)) : 0u;
            if (instWin != win) continue;
            GpuDynamicPartInstance inst = instances[i];
            UINT mapped = (raw < maxSlots) ? (raw & (kTier1SkinSlots - 1u)) : 0u;
            inst.skinFlagsBias = (inst.skinFlagsBias & ~kSkinIndexMask) | mapped;
            chunk.push_back(inst);
        }
        if (!chunk.empty()) {
            renderPartsWindow(ctx, passMode, chunk.data(), static_cast<int>(chunk.size()),
                lightmapView, hasDepth, width, height, win);
        }
    }
    return true;
}

}  // namespace dx12mc::gpu_entities
