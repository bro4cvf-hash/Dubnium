#pragma once
// Inline command-list state-binding helpers keeping dx12_device_cmd.h under 350 lines.
// Included at the bottom of dx12_device_cmd.h (after struct CommandContext).

namespace dx12mc {

inline void traceCmd(CommandContext* ctx, const char* op, uint64_t a = 0, uint32_t b = 0, uint32_t c = 0) {
    if (!ctx) return;
    const UINT idx = ctx->cmdTraceCursor++ & (CommandContext::kCmdTraceSize - 1u);
    ctx->cmdTrace[idx] = { op, a, b, c };
}

// Wave 2B: invalidate all cached command-list bindings (begin list, ExecuteBundle, etc.).
inline void invalidateCommandStateCaches(CommandContext* ctx) {
    if (!ctx) return;
    ctx->cachedPso = nullptr;
    for (int i = 0; i < 16; ++i) {
        ctx->vbCacheValid[i] = false;
        ctx->rootCbvCacheValid[i] = false;
    }
    ctx->ibCacheValid = false;
    ctx->scissorCacheValid = false;
    ctx->viewportCacheValid = false;
    ctx->topologyCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_UNDEFINED;
    ctx->omTargetsCacheValid = false;
    ctx->omRtvCountCache = 0;
    ctx->omHasDsvCache = false;
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    ctx->srvCacheCount = 0;
}

// Skip redundant SetDescriptorHeaps when the same single CBV_SRV_UAV heap is already bound.
inline void bindSingleDescHeap(CommandContext* ctx, ID3D12DescriptorHeap* heap, bool isDrawHeap) {
    if (!ctx || !ctx->commandList || !heap) return;
    if (ctx->boundDescHeap == heap) {
        ctx->drawHeapBound = isDrawHeap;
        return;
    }
    ID3D12DescriptorHeap* heaps[] = { heap };
    ctx->commandList->SetDescriptorHeaps(1, heaps);
    ctx->boundDescHeap = heap;
    ctx->drawHeapBound = isDrawHeap;
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    ctx->srvCacheCount = 0;
}

// Skip redundant SetGraphicsRootSignature when the same root signature is already bound.
inline void bindGraphicsRootSig(CommandContext* ctx, ID3D12RootSignature* rs) {
    if (!ctx || !ctx->commandList || !rs) return;
    if (ctx->boundGraphicsRootSig == rs) return;
    ctx->commandList->SetGraphicsRootSignature(rs);
    ctx->boundGraphicsRootSig = rs;
    for (int i = 0; i < 16; ++i) ctx->rootCbvCacheValid[i] = false;
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    ctx->srvCacheCount = 0;
    ctx->cachedPso = nullptr;
}

// Skip redundant SetComputeRootSignature when the same root signature is already bound.
inline void bindComputeRootSig(CommandContext* ctx, ID3D12RootSignature* rs) {
    if (!ctx || !ctx->commandList || !rs) return;
    if (ctx->boundComputeRootSig == rs) return;
    ctx->commandList->SetComputeRootSignature(rs);
    ctx->boundComputeRootSig = rs;
}

// Skip redundant RSSetViewports / RSSetScissorRects / IASetPrimitiveTopology calls.
inline void bindViewportAndScissor(CommandContext* ctx, UINT width, UINT height) {
    if (!ctx || !ctx->commandList || width == 0 || height == 0) return;
    D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
    D3D12_RECT sc{ 0, 0, static_cast<LONG>(width), static_cast<LONG>(height) };
    if (!ctx->viewportCacheValid ||
        ctx->viewportCache.TopLeftX != vp.TopLeftX ||
        ctx->viewportCache.TopLeftY != vp.TopLeftY ||
        ctx->viewportCache.Width != vp.Width ||
        ctx->viewportCache.Height != vp.Height ||
        ctx->viewportCache.MinDepth != vp.MinDepth ||
        ctx->viewportCache.MaxDepth != vp.MaxDepth) {
        ctx->commandList->RSSetViewports(1, &vp);
        ctx->viewportCache = vp;
        ctx->viewportCacheValid = true;
    }
    if (!ctx->scissorCacheValid ||
        ctx->scissorCache.left != sc.left ||
        ctx->scissorCache.top != sc.top ||
        ctx->scissorCache.right != sc.right ||
        ctx->scissorCache.bottom != sc.bottom) {
        ctx->commandList->RSSetScissorRects(1, &sc);
        ctx->scissorCache = sc;
        ctx->scissorCacheValid = true;
    }
}

inline void bindTopology(CommandContext* ctx, D3D12_PRIMITIVE_TOPOLOGY topo) {
    if (!ctx || !ctx->commandList) return;
    if (ctx->topologyCacheValid && ctx->topologyCache == topo) return;
    ctx->commandList->IASetPrimitiveTopology(topo);
    ctx->topologyCache = topo;
    ctx->topologyCacheValid = true;
}

inline uint32_t resourceStateHash(ID3D12Resource* res) {
    const uintptr_t rp = reinterpret_cast<uintptr_t>(res);
    return static_cast<uint32_t>((rp >> 6) ^ (rp >> 12) ^ (rp >> 19));
}

inline CommandContext::TrackedResourceEntry* findTrackedResState(CommandContext* ctx, ID3D12Resource* res) {
    const size_t cap = ctx->resourceStateTable.size();
    if (cap == 0) return nullptr;
    const size_t mask = cap - 1u;
    size_t idx = resourceStateHash(res) & mask;
    const uint32_t gen = ctx->resourceStateGen;
    for (;;) {
        auto& e = ctx->resourceStateTable[idx];
        if (e.gen != gen) return nullptr;
        if (e.res == res) return &e;
        idx = (idx + 1u) & mask;
    }
}

inline void growTrackedResState(CommandContext* ctx) {
    const size_t oldCap = ctx->resourceStateTable.size();
    const size_t newCap = (oldCap == 0) ? 128u : (oldCap * 2u);
    std::vector<CommandContext::TrackedResourceEntry> newTable(newCap);
    const size_t mask = newCap - 1u;
    const uint32_t gen = ctx->resourceStateGen;
    for (uint32_t& activeIdx : ctx->resourceStateActive) {
        const auto& old = ctx->resourceStateTable[activeIdx];
        size_t idx = resourceStateHash(old.res) & mask;
        while (newTable[idx].gen == gen) idx = (idx + 1u) & mask;
        newTable[idx] = old;
        activeIdx = static_cast<uint32_t>(idx);
    }
    ctx->resourceStateTable.swap(newTable);
}

inline void insertTrackedResState(CommandContext* ctx, ID3D12Resource* res,
    D3D12_RESOURCE_STATES state, bool isBuffer) {
    if ((ctx->resourceStateActive.size() + 1u) * 2u > ctx->resourceStateTable.size()) {
        growTrackedResState(ctx);
    }
    const size_t mask = ctx->resourceStateTable.size() - 1u;
    size_t idx = resourceStateHash(res) & mask;
    const uint32_t gen = ctx->resourceStateGen;
    while (ctx->resourceStateTable[idx].gen == gen) {
        idx = (idx + 1u) & mask;
    }
    ctx->resourceStateTable[idx] = { res, state, gen, isBuffer };
    ctx->resourceStateActive.push_back(static_cast<uint32_t>(idx));
}

inline void clearTrackedResStates(CommandContext* ctx) {
    ctx->resourceStateActive.clear();
    if (++ctx->resourceStateGen == 0) {
        for (auto& e : ctx->resourceStateTable) e.gen = 0;
        ctx->resourceStateGen = 1;
    }
}

inline void resetStateCache(CommandContext* ctx) {
    if (++ctx->stateCacheGen == 0) {
        std::memset(ctx->stateCache, 0, sizeof(ctx->stateCache));
        ctx->stateCacheGen = 1;
    }
}

// Wave 2B: single-lookup transition helper that appends to a batched barrier array.
inline bool appendTransition(CommandContext* ctx, ID3D12Resource* res,
    D3D12_RESOURCE_STATES fromInitial, D3D12_RESOURCE_STATES to,
    D3D12_RESOURCE_BARRIER* barriers, UINT& count, UINT maxCount,
    bool isBuffer = false) {
    if (!ctx || !res) return false;
    const uintptr_t rp = reinterpret_cast<uintptr_t>(res);
    const UINT scIdx = static_cast<UINT>(
        ((rp >> 6) ^ (rp >> 12)) & (CommandContext::kStateCacheSize - 1));
    const uint32_t scGen = ctx->stateCacheGen;
    if (ctx->stateCache[scIdx].gen == scGen &&
        ctx->stateCache[scIdx].res == res &&
        ctx->stateCache[scIdx].state == to) {
        return false;
    }
    CommandContext::TrackedResourceEntry* entry = findTrackedResState(ctx, res);
    D3D12_RESOURCE_STATES from;
    if (entry) {
        from = entry->state;
        if (from == to) {
            ctx->stateCache[scIdx] = { res, to, scGen };
            return false;
        }
        entry->state = to;
        entry->isBuffer = entry->isBuffer || isBuffer;
    } else {
        from = fromInitial;
        if (from == to) {
            ctx->stateCache[scIdx] = { res, to, scGen };
            return false;
        }
        insertTrackedResState(ctx, res, to, isBuffer);
    }
    ctx->stateCache[scIdx] = { res, to, scGen };
    if (count == maxCount) {
        ctx->commandList->ResourceBarrier(count, barriers);
        count = 0;
    }
    D3D12_RESOURCE_BARRIER& b = barriers[count++];
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = from;
    b.Transition.StateAfter = to;
    return true;
}

}  // namespace dx12mc
