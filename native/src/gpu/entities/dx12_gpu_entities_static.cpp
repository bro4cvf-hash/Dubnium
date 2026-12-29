// Persistent DEFAULT VRAM section buffers for static closed block entities (chests/shulkers).
// Zero per-frame CPU->GPU copy: each section uploads once into DEFAULT VRAM in section-local
// coordinates; each frame passes (gpuOffset, ox - camX, oy - camY, oz - camZ) via b1 root constants.

#include "dx12_gpu_entities_internal.h"

#include "dx12_device.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::gpu_entities {

namespace {

inline constexpr D3D12_RESOURCE_STATES kStaticReadState = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;

bool ensureStaticBufferLocked(ID3D12Device* dev) {
    if (gState.staticInstanceBuf) return true;
    uint64_t bytes = static_cast<uint64_t>(gState.maxStaticInstances) * sizeof(GpuEntityPartInstance);
    gState.staticInstanceBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, bytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_entities_static_instances");
    if (!gState.staticInstanceBuf) return false;
    gState.staticInstanceState = D3D12_RESOURCE_STATE_COMMON;
    gState.staticFreeList.clear();
    gState.staticFreeList.push_back({ 0, gState.maxStaticInstances });
    gState.staticDeferredFrees.clear();
    gState.staticUsedInstances = 0;
    return true;
}

void reclaimStaticFreesLocked() {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    reclaimRangeFreesLocked(gState.staticFreeList, gState.staticDeferredFrees,
        gState.staticUsedInstances, completed);
}

void freeSectionRangeLocked(const StaticSection& sec) {
    if (sec.count <= 0) return;
    DeviceContext& dc = deviceContextForJni();
    uint64_t targetFence = dc.queueFenceValue + 1;
    gState.staticDeferredFrees.push_back({ sec.gpuOffset, sec.count, targetFence });
}

void writeStaticFrameSrvsLocked(ID3D12Device* dev, UINT base) {
    D3D12_SHADER_RESOURCE_VIEW_DESC instSrv{};
    instSrv.Format = DXGI_FORMAT_UNKNOWN;
    instSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    instSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    instSrv.Buffer.NumElements = static_cast<UINT>(gState.maxStaticInstances);
    instSrv.Buffer.StructureByteStride = sizeof(GpuEntityPartInstance);
    dev->CreateShaderResourceView(gState.staticInstanceBuf.Get(), &instSrv,
        descCpu(base + kDescPartInstances));

    D3D12_SHADER_RESOURCE_VIEW_DESC vertSrv{};
    vertSrv.Format = DXGI_FORMAT_UNKNOWN;
    vertSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    vertSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    vertSrv.Buffer.NumElements = static_cast<UINT>(gState.maxArenaVertices);
    vertSrv.Buffer.StructureByteStride = sizeof(GpuEntityVertex);
    dev->CreateShaderResourceView(gState.vertexArena.Get(), &vertSrv,
        descCpu(base + kDescVertexArena));

    D3D12_SHADER_RESOURCE_VIEW_DESC idxSrv{};
    idxSrv.Format = DXGI_FORMAT_UNKNOWN;
    idxSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
    idxSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    idxSrv.Buffer.NumElements = static_cast<UINT>(gState.maxArenaIndices);
    idxSrv.Buffer.StructureByteStride = sizeof(uint32_t);
    dev->CreateShaderResourceView(gState.indexArena.Get(), &idxSrv,
        descCpu(base + kDescIndexArena));
}

}  // namespace

void shutdownStaticSectionsLocked() {
    gState.staticSections.clear();
    gState.staticSectionCount.store(0, std::memory_order_release);
    gState.staticFreeList.clear();
    gState.staticDeferredFrees.clear();
    gState.staticUsedInstances = 0;
    gState.staticInstanceBuf.Reset();
    gState.staticInstanceState = D3D12_RESOURCE_STATE_COMMON;
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.cachedStaticSrvBuf[s] = nullptr;
        gState.cachedLightmapCpu[s][kStaticPassIdx] = 0;
    }
}

bool uploadStaticSection(uint64_t sectionKey, float ox, float oy, float oz, int passMode,
                         const GpuEntityPartInstance* instances, int instanceCount) {
    if (!instances || instanceCount <= 0) {
        removeStaticSection(sectionKey);
        return false;
    }
    if (passMode < kPassOpaque || passMode >= kPassCount) passMode = kPassOpaque;

    TimedLockGuard lock(gState.mutex, kMtxEntities);
    if (!gState.ready) return false;
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    if (!ensureStaticBufferLocked(dc.device.Get())) {
        auto stale = gState.staticSections.find(sectionKey);
        if (stale != gState.staticSections.end()) {
            freeSectionRangeLocked(stale->second); gState.staticSections.erase(stale); gState.staticSectionCount.store(static_cast<uint32_t>(gState.staticSections.size()), std::memory_order_release);
        }
        return false;
    }

    reclaimStaticFreesLocked();

    auto existing = gState.staticSections.find(sectionKey);
    if (existing != gState.staticSections.end()) {
        freeSectionRangeLocked(existing->second);
        gState.staticSections.erase(existing); gState.staticSectionCount.store(static_cast<uint32_t>(gState.staticSections.size()), std::memory_order_release);
    }

    int gpuOffset = allocFromFreeList(gState.staticFreeList, instanceCount, gState.staticUsedInstances);
    if (gpuOffset < 0) {
        setErr("gpu_entities static instance VRAM arena full");
        return false;
    }

    size_t byteSize = static_cast<size_t>(instanceCount) * sizeof(GpuEntityPartInstance);
    ID3D12Resource* src = nullptr;
    uint64_t srcOff = 0;
    if (!stageBytesLocked(instances, byteSize, 16, src, srcOff)) {
        gState.staticFreeList.push_back({ gpuOffset, instanceCount });
        coalesceFreeList(gState.staticFreeList);
        gState.staticUsedInstances -= instanceCount;
        return false;
    }

    uint64_t dstOff = static_cast<uint64_t>(gpuOffset) * sizeof(GpuEntityPartInstance);
    gState.pendingUploadRanges[gState.activeUploadSlot % kFrameSlots].add(
        reinterpret_cast<uintptr_t>(gState.staticInstanceBuf.Get()), dstOff, dstOff + byteSize);
    gState.pendingCopies.push_back({
        src,
        srcOff,
        gState.staticInstanceBuf.Get(),
        dstOff,
        static_cast<uint64_t>(byteSize)
    });

    uint32_t maxIdx = 0;
    for (int i = 0; i < instanceCount; ++i) {
        if (instances[i].indexCount > maxIdx) maxIdx = instances[i].indexCount;
    }

    StaticSection sec{ sectionKey, ox, oy, oz, passMode, gpuOffset, instanceCount, maxIdx };
    gState.staticSections[sectionKey] = sec; gState.staticSectionCount.store(static_cast<uint32_t>(gState.staticSections.size()), std::memory_order_release); return true;
}

void removeStaticSection(uint64_t sectionKey) {
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    auto it = gState.staticSections.find(sectionKey);
    if (it == gState.staticSections.end()) return;
    freeSectionRangeLocked(it->second); gState.staticSections.erase(it); gState.staticSectionCount.store(static_cast<uint32_t>(gState.staticSections.size()), std::memory_order_release);
}

void clearStaticSections() {
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    for (const auto& kv : gState.staticSections) freeSectionRangeLocked(kv.second);
    gState.staticSections.clear(); gState.staticSectionCount.store(0, std::memory_order_release);
}

int getStaticSectionCount() { return static_cast<int>(gState.staticSectionCount.load(std::memory_order_acquire)); }
int getStaticInstanceCount() {
    TimedLockGuard lock(gState.mutex, kMtxEntities); int total = 0;
    for (const auto& kv : gState.staticSections) total += kv.second.count;
    return total;
}

void renderStaticSections(CommandContext* ctx, double camX, double camY, double camZ,
                          Dx12Object* lightmapView, bool hasDepth, bool /*flipY*/,
                          int width, int height) {
    if (!ctx || !ctx->commandList || gState.staticSectionCount.load(std::memory_order_acquire) == 0) return;

    struct DrawItem {
        uint32_t gpuOffset;
        uint32_t count;
        uint32_t maxIdxCount;
        float dx, dy, dz;
        int passMode;
    };

    ID3D12GraphicsCommandList* list = ctx->commandList;
    ID3D12RootSignature* rootSig = nullptr;
    bool useUnivRootSig = false;
    ID3D12PipelineState* psos[kPassCount] = {};
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr = 0;
    D3D12_GPU_DESCRIPTOR_HANDLE frameDescGpu{};
    D3D12_GPU_DESCRIPTOR_HANDLE bindlessDescGpu{};
    static thread_local std::vector<DrawItem> sDrawItems;
    sDrawItems.clear();

    {
        TimedLockGuard lock(gState.mutex, kMtxEntities);
        if (!gState.ready || !gState.staticInstanceBuf || gState.staticSections.empty()) return;
        DeviceContext& dc = deviceContextForJni();
        if (!dc.device) return;
        ID3D12Device* dev = dc.device.Get();

        const bool inPass = (ctx->inRenderPass != 0);
        syncCommandListGeneration(ctx);
        if (!inPass) ensureBootstrapUploadsLocked(ctx);

        UINT slot = ctx->currentListSlot % kFrameSlots;
        markSlotUsed(slot);

        if (!inPass && !gState.pendingSkinTransitions.empty()) {
            D3D12_RESOURCE_BARRIER barriers[64];
            UINT bCount = 0;
            appendPendingSkinTransitionsLocked(ctx, barriers, bCount, 64);
            if (bCount > 0) list->ResourceBarrier(bCount, barriers);
        }
        if (!inPass && lightmapView && lightmapView->sourceTexture)
            transitionTextureTo(ctx, lightmapView->sourceTexture, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);

        const UINT passIdx = kStaticPassIdx;
        UINT base = frameDescBase(slot, passIdx);
        if (gState.cachedStaticSrvBuf[slot] != gState.staticInstanceBuf.Get()) {
            writeStaticFrameSrvsLocked(dev, base);
            gState.cachedStaticSrvBuf[slot] = gState.staticInstanceBuf.Get();
        }
        const uint64_t lmKey = (lightmapView && lightmapView->cpuHandle.ptr != 0)
            ? static_cast<uint64_t>(lightmapView->cpuHandle.ptr) : 1ull;
        if (gState.cachedLightmapCpu[slot][passIdx] != lmKey) {
            if (lmKey != 1ull) {
                dev->CopyDescriptorsSimple(1, descCpu(base + kDescLightmap), lightmapView->cpuHandle,
                    D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            } else {
                dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc,
                    descCpu(base + kDescLightmap));
            }
            gState.cachedLightmapCpu[slot][passIdx] = lmKey;
        }

        D3D12_RESOURCE_BARRIER b[3] = {};
        UINT nb = 0;
        if (gState.staticInstanceState != kStaticReadState) {
            b[nb].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[nb].Transition.pResource = gState.staticInstanceBuf.Get();
            b[nb].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[nb].Transition.StateBefore = gState.staticInstanceState;
            b[nb].Transition.StateAfter = kStaticReadState;
            gState.staticInstanceState = kStaticReadState;
            ++nb;
        }
        if (gState.vertexArena && gState.vertexState != kVertexArenaReadState) {
            b[nb].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[nb].Transition.pResource = gState.vertexArena.Get();
            b[nb].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[nb].Transition.StateBefore = gState.vertexState;
            b[nb].Transition.StateAfter = kVertexArenaReadState;
            gState.vertexState = kVertexArenaReadState;
            ++nb;
        }
        if (gState.indexArena && gState.indexState != kIndexArenaReadState) {
            b[nb].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b[nb].Transition.pResource = gState.indexArena.Get();
            b[nb].Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b[nb].Transition.StateBefore = gState.indexState;
            b[nb].Transition.StateAfter = kIndexArenaReadState;
            gState.indexState = kIndexArenaReadState;
            ++nb;
        }
        if (nb > 0 && !inPass) list->ResourceBarrier(nb, b);

        int revZ = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;
        int depthIdx = hasDepth ? 1 : 0;
        rootSig = gState.rootSig.Get();
        useUnivRootSig = gState.useUnivRootSig;
        for (int p = 0; p < kPassCount; ++p) psos[p] = gState.entityPullPso[p][depthIdx][revZ].Get();
        frameCbvAddr = gState.frameUniformGpuVa[slot] +
            static_cast<UINT64>(gState.activeFrameCbvSlot[slot]) * sizeof(GpuEntityFrameUniforms);
        frameDescGpu = descGpu(base);
        // Tier 1 clamps maxSkinSlots == kTier1SkinSlots (128), so all valid skins sit in window 0.
        bindlessDescGpu = descGpu(0u);

        sDrawItems.reserve(gState.staticSections.size());
        for (const auto& kv : gState.staticSections) {
            const StaticSection& s = kv.second;
            if (s.count <= 0 || s.maxIdxCount == 0) continue;
            sDrawItems.push_back({
                static_cast<uint32_t>(s.gpuOffset),
                static_cast<uint32_t>(s.count),
                s.maxIdxCount,
                static_cast<float>(static_cast<double>(s.ox) - camX),
                static_cast<float>(static_cast<double>(s.oy) - camY),
                static_cast<float>(static_cast<double>(s.oz) - camZ),
                s.passMode
            });
        }
    }

    if (sDrawItems.empty() || !ensureEntitiesHeapBound(ctx)) return;
    if (sDrawItems.size() > 1) {
        std::sort(sDrawItems.begin(), sDrawItems.end(),
            [](const DrawItem& a, const DrawItem& b) { return a.passMode < b.passMode; });
    }
    bindGraphicsRootSig(ctx, rootSig);
    bindTopology(ctx, D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    bindViewportAndScissor(ctx, static_cast<UINT>(width), static_cast<UINT>(height));

    const UINT constRootIdx = useUnivRootSig ? 0u : 1u;
    if (useUnivRootSig) {
        list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(4, bindlessDescGpu);
    } else {
        list->SetGraphicsRootConstantBufferView(0, frameCbvAddr);
        list->SetGraphicsRootDescriptorTable(2, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(3, frameDescGpu);
        list->SetGraphicsRootDescriptorTable(4, bindlessDescGpu);
    }

    int boundPass = -1;
    for (const DrawItem& d : sDrawItems) {
        if (d.passMode != boundPass) {
            boundPass = d.passMode;
            list->SetPipelineState(psos[boundPass]);
        }
        uint32_t rc[4];
        rc[0] = d.gpuOffset;
        std::memcpy(&rc[1], &d.dx, 4);
        std::memcpy(&rc[2], &d.dy, 4);
        std::memcpy(&rc[3], &d.dz, 4);
        list->SetGraphicsRoot32BitConstants(constRootIdx, 4, rc, 0);
        list->DrawInstanced(d.maxIdxCount, d.count, 0, 0);
    }

    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    ctx->topologyCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_UNDEFINED;
    ctx->rootCbvCacheValid[useUnivRootSig ? 1 : 0] = false;
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    if (width > 0 && height > 0) {
        ctx->viewportCacheValid = false;
        ctx->scissorCacheValid = false;
    }
}

}  // namespace dx12mc::gpu_entities
