// GPU-driven D3D12 terrain engine implementation for DirectXmod (MC 26.2).
// Owns persistent mega-arena vertex buffer, shared static quad index buffer,
// 3-slot mapped upload staging ring, section descriptor buffer, reverse-Z MIN
// Hi-Z depth pyramid, cs_5_1 frustum/Hi-Z/bucket culling, and ExecuteIndirect
// graphics pipelines.
//
// This TU holds the global state definition, init(), and public query getters.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain {

namespace detail {
TerrainState gState;
}  // namespace detail

using namespace detail;

// ---------------------------------------------------------------------------
// Public API (init & queries)
// ---------------------------------------------------------------------------

bool init(int maxVertices, int maxSections, bool use20ByteVerts) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    gState.use20ByteVerts = use20ByteVerts;
    gState.vertexStride = use20ByteVerts ? 20u : 16u;
    gState.maxVertices = (maxVertices > 0) ? maxVertices : kDefaultMaxVertices;
    gState.maxSections = (maxSections > 0) ? maxSections : kDefaultMaxSections;
    gState.maxSolidArgs = static_cast<uint32_t>(gState.maxSections) * kMaxArgsFactor;
    gState.maxCutoutArgs = static_cast<uint32_t>(gState.maxSections) * kMaxArgsFactor;
    gState.maxTranslucentArgs = static_cast<uint32_t>(gState.maxSections);
    gState.sortKeyCapacity = nextPow2(std::max<uint32_t>(kSortFastN, gState.maxTranslucentArgs));
    gState.flushedTranslucentSections = 0;
    gState.countsZeroed = false;
    gState.lastError.clear();

    // 1. Mega-arena vertex buffer & 3. Section descriptor buffer (shared with dx12_scene when enabled)
    uint64_t arenaBytes = static_cast<uint64_t>(gState.maxVertices) * gState.vertexStride;
    uint64_t secBytes = static_cast<uint64_t>(gState.maxSections) * sizeof(GpuSectionDesc);
    if (!scene::isReady()) {
        // Lazily initialize dx12_scene so universal root sig + bindlessHeap are always available.
        scene::init(gState.maxVertices, gState.maxSections, 65536, gState.use20ByteVerts);
    }
    ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
    ID3D12DescriptorHeap* sBindless = scene::getBindlessHeap();
    if (!sRootSig || !sBindless) {
        setErr("dx12_scene universal root signature / bindlessHeap unavailable");
        return false;
    }
    gState.univRootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
    gState.univRootSigActive = true;
    gState.useBindlessHeap = true;
    bool canShare = false;
    if (scene::isReady()) {
        ID3D12Resource* sArena = scene::getVertexArena();
        ID3D12Resource* sSec = scene::getSectionBuffer();
        if (sArena && sSec
            && scene::getVertexArenaBytes() >= arenaBytes
            && scene::getMaxSections() >= static_cast<uint32_t>(gState.maxSections)
            && scene::getVertexStrideBytes() == gState.vertexStride) {
            gState.vertexArena = sArena;   // AddRef alias; dx12_scene retains ownership
            gState.sectionBuffer = sSec;   // AddRef alias; dx12_scene retains ownership
            canShare = true;
        }
    }
    gState.sharedTerrain = canShare;
    if (!canShare) {
        gState.vertexArena = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, arenaBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_terrain_vertex_arena");
        if (!gState.vertexArena) return false;
    }

    // 2. Shared static quad index buffer (65536 quads = 393,216 R32_UINT indices = 1.5 MiB)
    uint64_t ibBytes = static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t);
    gState.indexBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, ibBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_terrain_index_buffer");
    gState.indexInitStaging = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, ibBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_index_staging");
    if (!gState.indexBuffer || !gState.indexInitStaging) return false;
    {
        uint32_t* dst = nullptr;
        D3D12_RANGE noRead{ 0, 0 };
        if (FAILED(gState.indexInitStaging->Map(0, &noRead, reinterpret_cast<void**>(&dst))) || !dst) {
            setErr("Map index staging failed");
            return false;
        }
        for (uint32_t q = 0; q < kMaxQuadsPerSectionBucket; ++q) {
            uint32_t v = q * 4u;
            uint32_t i = q * 6u;
            dst[i + 0] = v + 0u;
            dst[i + 1] = v + 1u;
            dst[i + 2] = v + 2u;
            dst[i + 3] = v + 2u;
            dst[i + 4] = v + 3u;
            dst[i + 5] = v + 0u;
        }
        gState.indexInitStaging->Unmap(0, nullptr);
        gState.indexBufReady = false;
    }
    if (!initSectionIdBufferLocked(dev)) return false;

    // 3. Section descriptor buffer (already aliased when sharedTerrain == true)
    if (!canShare) {
        gState.sectionBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, secBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_terrain_sections");
        if (!gState.sectionBuffer) return false;
    }

    // 4. Indirect argument buffers + translucent sort buffers + count buffer (3 uints: solid, cutout, translucent)
    uint64_t argBytes = static_cast<uint64_t>(gState.maxSolidArgs) * sizeof(GpuTerrainDrawCmd);
    uint64_t transArgBytes = static_cast<uint64_t>(gState.maxTranslucentArgs) * sizeof(GpuTerrainDrawCmd);
    uint64_t transKeyBytes = static_cast<uint64_t>(gState.sortKeyCapacity) * sizeof(uint32_t) * 2u;
    gState.solidArgBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, argBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_solid_args");
    gState.cutoutArgBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, argBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_cutout_args");
    gState.translucentArgBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, transArgBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_translucent_args");
    gState.translucentSortedArgBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, transArgBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_translucent_sorted_args");
    gState.translucentSortKeys = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, transKeyBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_translucent_sort_keys");
    gState.countBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, 256,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_counts");
    uint32_t visWords = std::max(1u, static_cast<uint32_t>((gState.maxSections + 31) / 32));
    uint64_t visBytes = alignUp(static_cast<uint64_t>(visWords) * sizeof(uint32_t), 256ull);
    gState.visBitsBuf[0] = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, visBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_vis_bits_0");
    gState.visBitsBuf[1] = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, visBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_vis_bits_1");
    if (!gState.solidArgBuffer || !gState.cutoutArgBuffer
        || !gState.translucentArgBuffer || !gState.translucentSortedArgBuffer
        || !gState.translucentSortKeys || !gState.countBuffer
        || !gState.visBitsBuf[0] || !gState.visBitsBuf[1]) return false;
    gState.visBitsState[0] = D3D12_RESOURCE_STATE_COMMON;
    gState.visBitsState[1] = D3D12_RESOURCE_STATE_COMMON;
    gState.hasValidPrevVis = false;
    gState.visParity = 0;
    if (!initGraphVisBuffersLocked(dev, visWords, visBytes)) return false;

    // 5. Per-frame-slot CBV ring (supports multiple passes per command list) & staging ring
    D3D12_RANGE noRead{ 0, 0 };
    uint64_t frameCbBytes = static_cast<uint64_t>(kMaxFrameUniformsPerSlot) * 256ull;
    for (UINT i = 0; i < kFrameSlots; ++i) {
        gState.frameUniformBuf[i] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, frameCbBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_frame_cb");
        if (!gState.frameUniformBuf[i]) return false;
        void* p = nullptr;
        if (FAILED(gState.frameUniformBuf[i]->Map(0, &noRead, &p))) return false;
        gState.frameUniformPtr[i] = static_cast<uint8_t*>(p);
        std::memset(p, 0, static_cast<size_t>(frameCbBytes));
        gState.frameUniformCursor[i] = 0;
        gState.frameUniformActiveOffset[i] = 0;
        if (!gState.sharedTerrain) {
            gState.stagingRing[i] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, kStagingSlotBytes,
                D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_staging");
            if (!gState.stagingRing[i]) return false;
            if (FAILED(gState.stagingRing[i]->Map(0, &noRead, &p))) return false;
            gState.stagingPtr[i] = static_cast<uint8_t*>(p);
        } else {
            gState.stagingRing[i].Reset();
            gState.stagingPtr[i] = nullptr;
        }
        gState.stagingCursor[i] = 0;
        gState.slotPendingFence[i] = 0;
        gState.slotCopyFence[i] = 0;
    }

    // 6. Dedicated CPU-only UAV heap (shader-visible descriptors live in shared drawHeap)
    D3D12_DESCRIPTOR_HEAP_DESC hd{};
    hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    hd.NumDescriptors = 1;
    hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_NONE;
    if (FAILED(dev->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&gState.cpuUavHeap)))) {
        setErr("Create CPU-only UAV heap failed");
        return false;
    }

    // Pre-create CPU-only raw UAV for ClearUnorderedAccessViewUint on count buffer (3 uints: solid, cutout, translucent)
    {
        D3D12_UNORDERED_ACCESS_VIEW_DESC uavd{};
        uavd.Format = DXGI_FORMAT_R32_TYPELESS;
        uavd.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        uavd.Buffer.FirstElement = 0;
        uavd.Buffer.NumElements = 3;
        uavd.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
        dev->CreateUnorderedAccessView(gState.countBuffer.Get(), nullptr, &uavd,
            gState.cpuUavHeap->GetCPUDescriptorHandleForHeapStart());
    }

    // 7. Compile & create compute + graphics pipelines
    if (!createComputePipelines(dev)) return false;
    if (!createGraphicsPipelines(dev)) return false;

    // 7b. Initialize SM 6.5 Amplification + Mesh Shader fast path (optional)
    char* msEnv = nullptr;
    size_t msEnvLen = 0;
    _dupenv_s(&msEnv, &msEnvLen, "DX12_TERRAIN_MESH");
    gState.meshShaderEnvDisabled = (msEnv && msEnv[0] == '0' && msEnv[1] == '\0');
    std::free(msEnv);
    gState.meshShaderUserEnabled = !gState.meshShaderEnvDisabled;
    gState.meshShaderInitOk = false;
    gState.lastSectionCount = 0;
    resetDescriptorCachesLocked();
    if (!gState.use20ByteVerts && dc.meshShaderTier >= D3D12_MESH_SHADER_TIER_1) {
        gState.meshShaderInitOk = gpu_terrain_mesh::init(dev);
        if (gState.meshShaderInitOk) {
            dbgLogInfo("[gpu_terrain] SM 6.5 mesh shader path initialized (env=%s)",
                gState.meshShaderEnvDisabled ? "disabled" : "enabled");
        } else {
            dbgLogInfo("[gpu_terrain] SM 6.5 mesh shader init failed, falling back to ExecuteIndirect: %s",
                gpu_terrain_mesh::getLastError().c_str());
        }
    }

    // 8. Initialize allocator & section tracking
    {
        std::lock_guard<std::mutex> ulock(gState.uploadMutex);
        tlsfResetLocked();
        tlsfInsertFreeBlockLocked(0, gState.maxVertices);
        gState.deferredFrees.clear();
        gState.usedVertices = 0;
        gState.sectionValid.assign(static_cast<size_t>(gState.maxSections), 0);
        gState.sectionHasTranslucent.assign(static_cast<size_t>(gState.maxSections), 0);
        gState.activeSections.store(0, std::memory_order_release);
        gState.activeTranslucentSections.store(0, std::memory_order_release);
        gState.validHighWater.store(0u, std::memory_order_release);
        gState.translucentRevision.store(0, std::memory_order_release);
        std::memset(gState.stagingPendingCount, 0, sizeof(gState.stagingPendingCount));
        gState.pendingCopies.clear();
    }
    gState.translucentSortValid = false;
    gState.indirectCullValid = false;
    gState.lastSortCamValid = false;
    gState.lastSortTransRev = UINT64_MAX;
    gState.hizValid = false;
    gState.lastCmdCtx = nullptr;
    gState.ready.store(true, std::memory_order_release);

    std::fprintf(stderr,
        "[dx12-terrain] initialized: maxVerts=%d stride=%u maxSections=%d sharedArena=%s univRootSig=%s bindlessHeap=%s meshPath=%s\n",
        gState.maxVertices, gState.vertexStride, gState.maxSections,
        gState.sharedTerrain ? "true" : "false",
        gState.univRootSigActive ? "true" : "false",
        gState.useBindlessHeap ? "true" : "false",
        gState.meshShaderInitOk ? "true" : "false");
    return true;
}

bool isReady() {
    return gState.ready.load(std::memory_order_acquire);
}

int getMeshShaderTier() {
    return deviceContextForJni().meshShaderTier;
}

int getRaytracingTier() {
    return deviceContextForJni().raytracingTier;
}

bool isMeshShaderActive() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return isMeshShaderActiveLocked();
}

void setMeshShaderEnabled(bool enabled) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.meshShaderUserEnabled = enabled;
}

int getArenaUsedVertices() {
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    return gState.usedVertices;
}

int getArenaCapacityVertices() {
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    return gState.maxVertices;
}

int getActiveSectionCount() {
    return gState.activeSections.load(std::memory_order_acquire);
}

const std::string& getLastError() {
    return gState.lastError;
}

HiZPyramidInfo getHiZPyramidInfo() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    HiZPyramidInfo info{};
    if (!gState.ready.load(std::memory_order_acquire) || !gState.hizValid || !gState.hizTex
        || gState.hizWidth <= 0 || gState.hizHeight <= 0 || gState.hizMipCount == 0
        || gState.hizLastReverseZ == UINT32_MAX) {
        return info;
    }
    info.texture = gState.hizTex.Get();
    info.width = gState.hizWidth;
    info.height = gState.hizHeight;
    info.mipCount = static_cast<uint32_t>(gState.hizMipCount);
    info.reverseZ = (gState.hizLastReverseZ != 0u);
    info.valid = true;
    return info;
}

ActiveTargetInfo getActiveTargetInfo() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    ActiveTargetInfo info{};
    if (!gState.ready.load(std::memory_order_acquire)) {
        return info;
    }
    info.vertexArena = gState.vertexArena.Get();
    info.sectionBuffer = gState.sectionBuffer.Get();
    info.vertexArenaBytes = static_cast<uint64_t>(gState.maxVertices) * gState.vertexStride;
    info.maxSections = static_cast<uint32_t>(gState.maxSections);
    info.vertexStride = gState.vertexStride;
    info.ready = (info.vertexArena != nullptr && info.sectionBuffer != nullptr);
    info.meshShaderActive = isMeshShaderActiveLocked();
    info.sharedArena = gState.sharedTerrain;
    info.univRootSig = gState.univRootSigActive;
    info.useBindlessHeap = gState.useBindlessHeap;
    return info;
}

}  // namespace dx12mc::gpu_terrain
