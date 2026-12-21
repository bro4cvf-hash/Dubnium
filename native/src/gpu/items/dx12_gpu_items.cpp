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

    // 3. Persistent geometry arena (DEFAULT heap)
    const UINT64 vtxArenaBytes = static_cast<UINT64>(gState.maxVerts) * sizeof(GpuItemVertex);
    const UINT64 idxArenaBytes = static_cast<UINT64>(gState.maxIndices) * sizeof(uint32_t);
    gState.vertexArena = createBuffer(dev, D3D12_HEAP_TYPE_DEFAULT, vtxArenaBytes, D3D12_RESOURCE_STATE_COMMON);
    gState.indexArena = createBuffer(dev, D3D12_HEAP_TYPE_DEFAULT, idxArenaBytes, D3D12_RESOURCE_STATE_COMMON);
    if (!gState.vertexArena || !gState.indexArena) {
        setErr("Failed to create gpu_items persistent geometry arena");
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

    // Cache static vertexArena (t1) and indexArena (t2) SRVs across all frame/batch descriptor blocks.
    {
        D3D12_SHADER_RESOURCE_VIEW_DESC vtxSrv{};
        vtxSrv.Format = DXGI_FORMAT_UNKNOWN;
        vtxSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        vtxSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        vtxSrv.Buffer.FirstElement = 0;
        vtxSrv.Buffer.NumElements = gState.maxVerts;
        vtxSrv.Buffer.StructureByteStride = sizeof(GpuItemVertex);

        D3D12_SHADER_RESOURCE_VIEW_DESC idxSrv{};
        idxSrv.Format = DXGI_FORMAT_UNKNOWN;
        idxSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        idxSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        idxSrv.Buffer.FirstElement = 0;
        idxSrv.Buffer.NumElements = gState.maxIndices;
        idxSrv.Buffer.StructureByteStride = sizeof(uint32_t);

        for (UINT s = 0; s < kFrameSlots; ++s) {
            for (UINT b = 0; b < kMaxBatchesPerFrame; ++b) {
                UINT base = batchDescBase(s, b);
                dev->CreateShaderResourceView(gState.vertexArena.Get(), &vtxSrv, descCpu(base + kDescVertices));
                dev->CreateShaderResourceView(gState.indexArena.Get(), &idxSrv, descCpu(base + kDescIndices));
            }
        }
    }

    // 4. Per-frame UPLOAD buffers (staging ring, instance ring, frame CBV ring)
    const UINT64 instBytes = static_cast<UINT64>(gState.maxInstances) * sizeof(GpuItemInstance);
    const UINT64 cbvBytes = static_cast<UINT64>(kMaxFrameCbvSlots) * sizeof(GpuItemFrameUniforms);
    D3D12_RANGE zeroRange{ 0, 0 };

    for (UINT s = 0; s < kFrameSlots; ++s) {
        // stagingRing[s] is lazily allocated on first uploadMesh()
        gState.stagingRing[s].Reset();
        gState.stagingPtr[s] = nullptr;

        gState.instanceBuf[s] = createBuffer(dev, D3D12_HEAP_TYPE_UPLOAD,
            instBytes, D3D12_RESOURCE_STATE_GENERIC_READ);
        if (!gState.instanceBuf[s]) {
            setErr("Failed to create gpu_items instance upload buffer");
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

        gState.frameUniformBuf[s] = createBuffer(dev, D3D12_HEAP_TYPE_UPLOAD,
            cbvBytes, D3D12_RESOURCE_STATE_GENERIC_READ);
        if (!gState.frameUniformBuf[s]) {
            setErr("Failed to create gpu_items frame uniform upload buffer");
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
        "[dx12-items] initialized: maxVerts=%u maxIndices=%u maxInstances=%u univRootSig=true bindlessHeap=true sharedWhiteTex=true\n",
        gState.maxVerts, gState.maxIndices, gState.maxInstances);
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

void beginFrame() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.frameSlot = (gState.frameSlot + 1) % kFrameSlots;
    UINT s = gState.frameSlot;
    gState.batchCursor[s] = 0;
    gState.instanceCursor[s] = 0;
    gState.frameCbvCursor[s] = 0;
    gState.activeFrameCbvSlot[s] = 0;

    if (gState.stagingCursor[s] > 0 || !gState.overflow[s].empty()) {
        DeviceContext& dc = deviceContextForJni();
        if (dc.queueFence) {
            uint64_t completed = dc.queueFence->GetCompletedValue();
            if (completed >= gState.slotPendingFence[s]) {
                bool slotHasPendingCopy = false;
                ID3D12Resource* ringRes = gState.stagingRing[s].Get();
                for (const PendingCopy& pc : gState.pendingCopies) {
                    if (pc.src == ringRes) {
                        slotHasPendingCopy = true;
                        break;
                    }
                    for (const auto& ob : gState.overflow[s]) {
                        if (pc.src == ob.res.Get()) {
                            slotHasPendingCopy = true;
                            break;
                        }
                    }
                    if (slotHasPendingCopy) break;
                }
                if (!slotHasPendingCopy) {
                    gState.stagingCursor[s] = 0;
                    for (auto& ob : gState.overflow[s]) {
                        if (ob.res && ob.mapped && ob.size > 0 &&
                            gState.overflowPoolBytes + ob.size <= kOverflowPoolMaxBytes) {
                            gState.overflowPoolBytes += ob.size;
                            gState.overflowPool.push_back(std::move(ob));
                        } else if (ob.res && ob.mapped) {
                            ob.res->Unmap(0, nullptr);
                        }
                    }
                    gState.overflow[s].clear();
                }
            }
        }
    }
    reclaimDeferredFreesLocked();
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
    normalizeVec3(copy.lightDir0);
    normalizeVec3(copy.lightDir1);

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuItemFrameUniforms);
    std::memcpy(dst, &copy, sizeof(GpuItemFrameUniforms));
    gState.lastFrameFlags = copy.flags;
    return true;
}

}  // namespace dx12mc::gpu_items
