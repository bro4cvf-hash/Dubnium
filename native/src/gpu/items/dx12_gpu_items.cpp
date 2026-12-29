// GPU-instanced, vertex-pulling D3D12 dropped-item engine implementation
// for DirectXmod (MC 26.2).

#include "dx12_gpu_items_internal.h"

#include "dx12_device.h"

#include <cstdio>
#include <cstring>

namespace dx12mc::gpu_items {

State gState;

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxVerts, uint32_t maxIndices, uint32_t maxInstances) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device is not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    const bool lowVram = dc.dedicatedVramBytes > 0 && dc.dedicatedVramBytes <= (2560ull * 1024 * 1024);
    gState.maxVerts = (maxVerts > 0) ? maxVerts : (lowVram ? kDefaultMaxVerts / 2 : kDefaultMaxVerts);
    gState.maxIndices = (maxIndices > 0) ? maxIndices : (lowVram ? kDefaultMaxIndices / 2 : kDefaultMaxIndices);
    gState.maxInstances = (maxInstances > 0) ? maxInstances : (lowVram ? kDefaultMaxInstances / 2 : kDefaultMaxInstances);
    gState.lastError.clear();

    // 0. Require dx12_scene shared core (root sig, bindlessHeap, whiteTex).
    if (!scene::ensureSharedCore() || !scene::getBindlessHeap() ||
        !scene::getUniversalRootSignature() || !scene::getWhiteTex()) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-items] dx12_scene shared core unavailable\n");
        }
        setErr("dx12_scene shared core not initialized");
        shutdownLocked();
        return false;
    }

    // 2. Root signature & PSO matrix
    if (!createRootSignatureLocked(dev) || !createPsosLocked(dev)) {
        shutdownLocked();
        return false;
    }

    // 3. Persistent geometry arena (share gpu_entities arena when available, else own-arena fallback)
    const gpu_entities::SharedArenaInfo sharedArena = gpu_entities::getSharedArenaInfo();
    ID3D12Resource* srvVertRes = nullptr;
    ID3D12Resource* srvIdxRes = nullptr;
    if (sharedArena.ready && sharedArena.vertexArena && sharedArena.indexArena &&
        sharedArena.maxVertices > 0 && sharedArena.maxIndices > 0) {
        gState.usingSharedArena = true;
        gState.usingSharedArenaAtomic.store(true, std::memory_order_release);
        gState.vertexArena.Reset();
        gState.indexArena.Reset();
        gState.vertexArenaGpuVa = sharedArena.vertexArenaGpuVa;
        gState.indexArenaGpuVa = sharedArena.indexArenaGpuVa;
        gState.maxVerts = static_cast<uint32_t>(sharedArena.maxVertices);
        gState.maxIndices = static_cast<uint32_t>(sharedArena.maxIndices);
        gState.vertexState = D3D12_RESOURCE_STATE_COMMON;
        gState.indexState = D3D12_RESOURCE_STATE_COMMON;
        gState.vertFreeList.clear();
        gState.idxFreeList.clear();
        gState.usedVerts = 0;
        gState.usedIndices = 0;
        srvVertRes = sharedArena.vertexArena;
        srvIdxRes = sharedArena.indexArena;
    } else {
        gState.usingSharedArena = false;
        gState.usingSharedArenaAtomic.store(false, std::memory_order_release);
        const UINT64 vtxArenaBytes = static_cast<UINT64>(gState.maxVerts) * sizeof(GpuItemVertex);
        const UINT64 idxArenaBytes = static_cast<UINT64>(gState.maxIndices) * sizeof(uint32_t);
        std::string bufErr;
        gState.vertexArena = gpu_d3d::createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, vtxArenaBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_items_vertex_arena", &bufErr);
        gState.indexArena = gpu_d3d::createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, idxArenaBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_items_index_arena", &bufErr);
        if (!gState.vertexArena || !gState.indexArena) {
            setErr(bufErr.empty() ? "Failed to create gpu_items persistent geometry arena" : bufErr);
            shutdownLocked();
            return false;
        }
        gState.vertexArenaGpuVa = gState.vertexArena->GetGPUVirtualAddress();
        gState.indexArenaGpuVa = gState.indexArena->GetGPUVirtualAddress();
        gState.vertexState = D3D12_RESOURCE_STATE_COMMON;
        gState.indexState = D3D12_RESOURCE_STATE_COMMON;
        gState.vertFreeList = { { 0, gState.maxVerts } };
        gState.idxFreeList = { { 0, gState.maxIndices } };
        gState.usedVerts = 0;
        gState.usedIndices = 0;
        srvVertRes = gState.vertexArena.Get();
        srvIdxRes = gState.indexArena.Get();
    }

    // Cache static vertexArena (t1) and indexArena (t2) SRVs across all frame/batch descriptor blocks.
    for (UINT s = 0; s < kFrameSlots; ++s) {
        for (UINT b = 0; b < kMaxBatchesPerFrame; ++b) {
            UINT base = batchDescBase(s, b);
            gpu_d3d::writeStructuredBufSrv(dev, srvVertRes, gState.maxVerts, sizeof(GpuItemVertex), descCpu(base + kDescVertices));
            gpu_d3d::writeStructuredBufSrv(dev, srvIdxRes, gState.maxIndices, sizeof(uint32_t), descCpu(base + kDescIndices));
        }
    }

    // 4. Per-frame UPLOAD buffers (instance ring, frame CBV ring)
    const UINT64 instBytes = static_cast<UINT64>(gState.maxInstances) * sizeof(GpuItemInstance);
    const UINT64 cbvBytes = static_cast<UINT64>(kMaxFrameCbvSlots) * sizeof(GpuItemFrameUniforms);
    D3D12_RANGE zeroRange{ 0, 0 };

    for (UINT s = 0; s < kFrameSlots; ++s) {
        std::string bufErr;
        gState.instanceBuf[s] = gpu_d3d::createUploadBuffer(dev, instBytes, "gpu_items_instance_buf", &bufErr);
        if (!gState.instanceBuf[s]) {
            setErr(bufErr.empty() ? "Failed to create gpu_items instance upload buffer" : bufErr);
            shutdownLocked();
            return false;
        }
        void* instMapped = nullptr;
        if (FAILED(gState.instanceBuf[s]->Map(0, &zeroRange, &instMapped)) || !instMapped) {
            setErr("Failed to map gpu_items instance upload buffer");
            shutdownLocked();
            return false;
        }
        gState.instancePtr[s] = static_cast<GpuItemInstance*>(instMapped);

        gState.frameUniformBuf[s] = gpu_d3d::createUploadBuffer(dev, cbvBytes, "gpu_items_frame_cbv", &bufErr);
        if (!gState.frameUniformBuf[s]) {
            setErr(bufErr.empty() ? "Failed to create gpu_items frame uniform upload buffer" : bufErr);
            shutdownLocked();
            return false;
        }
        void* cbvMapped = nullptr;
        if (FAILED(gState.frameUniformBuf[s]->Map(0, &zeroRange, &cbvMapped)) || !cbvMapped) {
            setErr("Failed to map gpu_items frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        gState.frameUniformPtr[s] = static_cast<uint8_t*>(cbvMapped);
        gState.frameUniformGpuVa[s] = gState.frameUniformBuf[s]->GetGPUVirtualAddress();
        std::memset(gState.frameUniformPtr[s], 0, static_cast<size_t>(cbvBytes));
        for (UINT b = 0; b < kMaxBatchesPerFrame; ++b) {
            gState.cachedInstOff[s][b] = UINT32_MAX;
            gState.cachedInstCnt[s][b] = 0;
        }
    }

    // 5. 1x1 white fallback Texture2D (shared from dx12_scene)
    gState.whiteTex = scene::getWhiteTex();  // AddRef alias; dx12_scene retains ownership

    gState.whiteSrvDesc = {};
    gState.whiteSrvDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    gState.whiteSrvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    gState.whiteSrvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    gState.whiteSrvDesc.Texture2D.MipLevels = 1;

    gState.ready = true;
    std::fprintf(stderr,
        "[dx12-items] initialized: maxVerts=%u maxIndices=%u maxInstances=%u sharedArena=%s univRootSig=true bindlessHeap=true sharedWhiteTex=true\n",
        gState.maxVerts, gState.maxIndices, gState.maxInstances, gState.usingSharedArena ? "true" : "false");
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    shutdownLocked();
}

bool isReady() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.ready;
}

bool isUsingSharedArena() {
    return gState.usingSharedArenaAtomic.load(std::memory_order_acquire);
}

void beginFrame() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.frameSlot = (gState.frameSlot + 1) % kFrameSlots;
    UINT s = gState.frameSlot;
    gState.batchCursor[s] = 0;
    gState.instanceCursor[s] = 0;
    gState.frameCbvCursor[s] = 0;
    gState.activeFrameCbvSlot[s] = 0;

    if (!gState.usingSharedArena) {
        DeviceContext& dc = deviceContextForJni();
        if (dc.queueFence) {
            gState.staging.recycleSlot(s, dc.queueFence->GetCompletedValue(), kOverflowPoolMaxBytes,
                [](ID3D12Resource* res) {
                    for (const PendingCopy& pc : gState.pendingCopies) {
                        if (pc.src == res) return true;
                    }
                    return false;
                });
        }
        reclaimDeferredFreesLocked();
    }
}

bool setFrameUniforms(CommandContext* /*ctx*/, const GpuItemFrameUniforms& u) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    UINT slot = gState.frameSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameCbvCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_items frameCbvCursor exhausted for frame slot");
        return false;
    }
    gState.frameCbvCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    GpuItemFrameUniforms copy = u;
    gpu_common::normalizeVec3(copy.lightDir0);
    gpu_common::normalizeVec3(copy.lightDir1);

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuItemFrameUniforms);
    std::memcpy(dst, &copy, sizeof(GpuItemFrameUniforms));
    gState.lastFrameFlags = copy.flags;
    return true;
}

}  // namespace dx12mc::gpu_items
