// Core helpers and shutdown() for dx12_gpu_terrain.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain {

namespace detail {

void setErr(const std::string& msg) {
    gState.lastError = msg;
    dbgLog("[gpu_terrain] %s", msg.c_str());
}

uint64_t alignUp(uint64_t v, uint64_t a) {
    return gpu_common::alignUp(v, a);
}

uint32_t nextPow2(uint32_t v) {
    return gpu_common::nextPow2(v);
}

ComPtr<ID3D12Resource> createBufferRes(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initState,
    const char* name) {
    std::string err;
    ComPtr<ID3D12Resource> res = gpu_d3d::createBufferRes(
        dev, heapType, sizeBytes, flags, initState, name, &err);
    if (!res && !err.empty()) {
        setErr(err);
    }
    return res;
}

ComPtr<ID3DBlob> compileShader(const char* src, const char* target,
    const D3D_SHADER_MACRO* defines, const char* label) {
    std::string err;
    ComPtr<ID3DBlob> blob = gpu_d3d::compileShader(
        src, "main", target, label, defines, &err);
    if (!blob && !err.empty()) {
        setErr(err);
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
        gState.sectionIdState = D3D12_RESOURCE_STATE_COMMON;
        gState.sectionState = D3D12_RESOURCE_STATE_COMMON;
        gState.solidArgState = D3D12_RESOURCE_STATE_COMMON;
        gState.cutoutArgState = D3D12_RESOURCE_STATE_COMMON;
        gState.translucentArgState = D3D12_RESOURCE_STATE_COMMON;
        gState.translucentSortedArgState = D3D12_RESOURCE_STATE_COMMON;
        gState.translucentSortKeysState = D3D12_RESOURCE_STATE_COMMON;
        gState.countState = D3D12_RESOURCE_STATE_COMMON;
        gState.visBitsState[0] = D3D12_RESOURCE_STATE_COMMON;
        gState.visBitsState[1] = D3D12_RESOURCE_STATE_COMMON;
        UINT slot = ctx->currentListSlot % kFrameSlots;
        gState.frameUniformCursor[slot] = 0;
        gState.frameUniformActiveOffset[slot] = 0;
        gState.transientTableCursor[slot] = 0;
    }
}

void transitionBuf(ID3D12GraphicsCommandList* list, ID3D12Resource* res,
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

void uavBarrier(ID3D12GraphicsCommandList* list, ID3D12Resource* res) {
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
    b.UAV.pResource = res;
    list->ResourceBarrier(1, &b);
}

bool isMeshShaderActiveLocked() {
    if (!gState.ready.load(std::memory_order_acquire)) return false;
    if (gState.use20ByteVerts) return false;
    if (!gState.meshShaderUserEnabled) return false;
    if (!gState.meshShaderInitOk) return false;
    if (!gpu_terrain_mesh::isAvailable()) return false;
    return deviceContextForJni().meshShaderTier >= D3D12_MESH_SHADER_TIER_1;
}

void resetDescriptorCachesLocked() {
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.hizCachedDepthRes[s] = nullptr;
        gState.hizCachedDepthFmt[s] = DXGI_FORMAT_UNKNOWN;
        gState.cullStaticDescValid[s] = false;
        gState.cullCachedHizRes[s] = nullptr;
        gState.cullCachedGraphVisRes[s] = nullptr;
        gState.visUavDescValid[s] = false;
        gState.transientTableCursor[s] = 0;
        for (UINT t = 0; t < kMaxTransientPassTables; ++t) {
            gState.meshPassCache[s][t] = {};
        }
    }
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT slot, UINT offset) {
    const UINT idx = slot * kDescriptorsPerSlot + offset;
    assert(idx < scene::kBindlessTerrainCount);
    return gpu_d3d::bindlessCpu(scene::kBindlessTerrainBase + idx);
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT slot, UINT offset) {
    const UINT idx = slot * kDescriptorsPerSlot + offset;
    assert(idx < scene::kBindlessTerrainCount);
    return gpu_d3d::bindlessGpu(scene::kBindlessTerrainBase + idx);
}

bool ensureTerrainHeapBound(CommandContext* ctx) {
    ID3D12DescriptorHeap* bh = scene::getBindlessHeap();
    if (!bh) return false;
    bindSingleDescHeap(ctx, bh, false);
    return true;
}

void markSlotUsed(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (slot < kFrameSlots) {
        gState.slotPendingFence[slot] = dc.queueFenceValue + 1;
    }
}

DXGI_FORMAT depthSrvFormat(DXGI_FORMAT fmt) {
    switch (fmt) {
        case DXGI_FORMAT_D32_FLOAT:
        case DXGI_FORMAT_R32_TYPELESS:
        case DXGI_FORMAT_R32_FLOAT:
            return DXGI_FORMAT_R32_FLOAT;
        case DXGI_FORMAT_D24_UNORM_S8_UINT:
        case DXGI_FORMAT_R24G8_TYPELESS:
            return DXGI_FORMAT_R24_UNORM_X8_TYPELESS;
        case DXGI_FORMAT_D16_UNORM:
        case DXGI_FORMAT_R16_TYPELESS:
            return DXGI_FORMAT_R16_UNORM;
        default:
            return DXGI_FORMAT_R32_FLOAT;
    }
}

}  // namespace detail

void shutdown() {
    using namespace detail;
    std::lock_guard<std::mutex> lock(gState.mutex);
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_relaxed) && !gState.vertexArena) return;
    gState.ready.store(false, std::memory_order_release);
    {
        std::string copyErr;
        waitCopyQueueIdle(copyErr);
    }

    for (UINT i = 0; i < kFrameSlots; ++i) {
        if (gState.graphVisBuf[i] && gState.graphVisPtr[i]) {
            gState.graphVisBuf[i]->Unmap(0, nullptr);
        }
        gState.graphVisPtr[i] = nullptr;
        gState.graphVisBuf[i].Reset();
        if (gState.frameUniformBuf[i] && gState.frameUniformPtr[i]) {
            gState.frameUniformBuf[i]->Unmap(0, nullptr);
        }
        gState.frameUniformPtr[i] = nullptr;
        gState.frameUniformBuf[i].Reset();
        gState.frameUniformCursor[i] = 0;
        gState.frameUniformActiveOffset[i] = 0;

        if (gState.stagingRing[i] && gState.stagingPtr[i]) {
            gState.stagingRing[i]->Unmap(0, nullptr);
        }
        gState.stagingPtr[i] = nullptr;
        gState.stagingRing[i].Reset();

        for (auto& ob : gState.overflow[i]) {
            if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
        }
        gState.overflow[i].clear();
    }
    for (auto& ob : gState.overflowPool) {
        if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
    }
    gState.overflowPool.clear();
    gState.overflowPoolBytes = 0;

    for (int p = 0; p < 3; ++p)
        for (int d = 0; d < 2; ++d)
            for (int r = 0; r < 2; ++r)
                for (int f = 0; f < 2; ++f)
                    gState.gfxPso[p][d][r][f].Reset();
    for (int r = 0; r < 2; ++r)
        for (int f = 0; f < 2; ++f)
            gState.gfxPsoTransDepth[r][f].Reset();

    gState.cmdSig.Reset();
    gState.translucentSortScatterPso.Reset();
    gState.translucentSortLocalMergePso.Reset();
    gState.translucentSortStepPso.Reset();
    gState.translucentSortInitPso.Reset();
    gState.translucentSortPso.Reset();
    gState.cullTranslucentOnlyPso.Reset();
    gState.cullPso.Reset();
    gState.hizDownsamplePso.Reset();
    gState.hizPass2Pso.Reset();
    gState.hizPass1Pso.Reset();
    gState.univRootSig.Reset();
    gState.hizTex.Reset();
    gState.hizWidth = gState.hizHeight = 0;
    gState.hizMipCount = 0;
    gState.hizValid = false;
    gState.hizLastReverseZ = UINT32_MAX;
    gState.hizLastDepthRes = nullptr;
    gState.hizBuiltGeometryRevision = UINT64_MAX;
    gState.geometryRevision = 0;
    gState.hasLastFrameCamera = false;

    gState.cpuUavHeap.Reset();
    gState.visBitsBuf[0].Reset();
    gState.visBitsBuf[1].Reset();
    gState.visBitsState[0] = D3D12_RESOURCE_STATE_COMMON;
    gState.visBitsState[1] = D3D12_RESOURCE_STATE_COMMON;
    gState.hasValidPrevVis = false;
    gState.visParity = 0;
    gState.graphVisWordCount = 0;
    gState.graphVisHash = 0;
    gState.graphVisRevision = 0;
    gState.lastCullGraphVisRev = UINT64_MAX;
    std::memset(gState.graphVisSlotRev, 0, sizeof(gState.graphVisSlotRev));
    gState.countBuffer.Reset();
    gState.translucentSortKeys.Reset();
    gState.translucentSortedArgBuffer.Reset();
    gState.translucentArgBuffer.Reset();
    gState.cutoutArgBuffer.Reset();
    gState.solidArgBuffer.Reset();
    gState.sectionBuffer.Reset();
    gState.indexInitStaging.Reset();
    gState.indexBuffer.Reset();
    gState.indexBufReady = false;
    gState.sectionIdInitStaging.Reset();
    gState.sectionIdBuffer.Reset();
    gState.sectionIdBufReady = false;
    gState.vertexArena.Reset();
    gState.sharedTerrain = false;

    tlsfResetLocked();
    gState.deferredFrees.clear();
    std::memset(gState.stagingPendingCount, 0, sizeof(gState.stagingPendingCount));
    gState.pendingCopies.clear();
    gState.sectionValid.clear();
    gState.sectionHasTranslucent.clear();
    gState.usedVertices = 0;
    gState.activeSections.store(0, std::memory_order_release);
    gState.activeTranslucentSections.store(0, std::memory_order_release);
    gState.validHighWater.store(0u, std::memory_order_release);
    gState.translucentRevision.store(0, std::memory_order_release);
    gState.translucentSortValid = false;
    gState.indirectCullValid = false;
    gState.lastSortCamValid = false;
    gState.lastSortTransRev = UINT64_MAX;
    gState.flushedTranslucentSections = 0;
    gState.countsZeroed = false;
    gState.sortKeyCapacity = 0;
    gState.lastSectionCount = 0;
    gState.lastCmdCtx = nullptr;
    gState.meshShaderInitOk = false;
    resetDescriptorCachesLocked();
    shutdownShadowResourcesLocked();
    gpu_terrain_mesh::shutdown();
}

}  // namespace dx12mc::gpu_terrain
