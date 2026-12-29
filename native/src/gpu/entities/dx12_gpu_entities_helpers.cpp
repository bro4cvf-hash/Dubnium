// Helpers, descriptor indexing, and free-list allocators for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"

#include "dx12_device.h"

#include <algorithm>
#include <cstdio>

namespace dx12mc::gpu_entities {

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

void setErr(const std::string& msg) {
    gState.lastError = msg;
    dbgLog("[gpu_entities] %s", msg.c_str());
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
    const UINT slot = (index < kBindlessSkinCount)
        ? (scene::kBindlessEntitiesBase + index)
        : (scene::kBindlessEntitiesFrameBase + (index - kBindlessSkinCount));
    return gpu_d3d::bindlessCpu(slot);
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index) {
    const UINT slot = (index < kBindlessSkinCount)
        ? (scene::kBindlessEntitiesBase + index)
        : (scene::kBindlessEntitiesFrameBase + (index - kBindlessSkinCount));
    return gpu_d3d::bindlessGpu(slot);
}

bool ensureEntitiesHeapBound(CommandContext* ctx) {
    ID3D12DescriptorHeap* bh = scene::getBindlessHeap();
    if (!bh) return false;
    bindSingleDescHeap(ctx, bh, false);
    return true;
}

UINT frameDescBase(UINT slot, UINT passIdx) {
    return kBindlessSkinCount +
        ((slot % kFrameSlots) * kMaxFramePasses + (passIdx % kMaxFramePasses)) * kFrameDescStride;
}

void markSlotUsed(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (slot < kFrameSlots) {
        gState.staging.slotFence[slot] = dc.queueFenceValue + 1;
    }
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

bool renderPartsTier1IfNeeded(CommandContext* ctx, int passMode,
                              const GpuEntityPartInstance* instances, int instanceCount,
                              Dx12Object* lightmapView, bool hasDepth,
                              int width, int height) {
    if (!gState.tier1Mode.load(std::memory_order_relaxed)) return false;
    UINT maxSlots = kTier1SkinSlots;
    {
        TimedLockGuard lock(gState.mutex, kMtxEntities);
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
