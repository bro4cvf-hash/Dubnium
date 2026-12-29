// GPU-driven, instanced, bindless D3D12 entity & shadow engine implementation
// for DirectXmod (MC 26.2).

#include "dx12_gpu_entities_internal.h"

#include "dx12_device.h"

#include <cstdio>
#include <cstring>

namespace dx12mc::gpu_entities {

State gState;

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(int maxArenaVertices, int maxArenaIndices, int maxInstances, int maxShadows) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();
    const bool isTier1 = (dc.resourceBindingTier == D3D12_RESOURCE_BINDING_TIER_1);
    gState.tier1Mode.store(isTier1, std::memory_order_relaxed);
    gState.maxSkinSlots = isTier1 ? kTier1SkinSlots : kBindlessSkinCount;
    if (isTier1) {
        static bool sLoggedTier1 = false;
        if (!sLoggedTier1) {
            sLoggedTier1 = true;
            std::fprintf(stderr, "[dx12-entities] Tier 1 mode active: 128-slot batched skin table\n");
            dbgLogInfo("[gpu_entities] Tier 1 mode active: 128-slot batched skin table");
        }
    }

    const int vramDiv = (dc.dedicatedVramBytes > 0 && dc.dedicatedVramBytes <= (2560ull * 1024 * 1024)) ? 2 : 1;
    gState.maxArenaVertices = (maxArenaVertices > 0) ? maxArenaVertices : kDefaultMaxArenaVertices / vramDiv;
    gState.maxArenaIndices  = (maxArenaIndices  > 0) ? maxArenaIndices  : kDefaultMaxArenaIndices / vramDiv;
    gState.maxInstances     = (maxInstances     > 0) ? maxInstances     : kDefaultMaxInstances / vramDiv;
    gState.maxShadows       = (maxShadows       > 0) ? maxShadows       : kDefaultMaxShadows / vramDiv;
    gState.lastError.clear();

    // 0. Lazily initialize dx12_scene shared core (root sig, bindlessHeap, whiteTex).
    scene::ensureSharedCore();
    const bool hasUnivRootSig = scene::isSharedCoreReady() && (scene::getUniversalRootSignature() != nullptr);
    gState.useBindlessHeap = scene::isSharedCoreReady() && (scene::getBindlessHeap() != nullptr);
    gState.useSharedWhiteTex = scene::isSharedCoreReady() && (scene::getWhiteTex() != nullptr);
    if (!hasUnivRootSig || !gState.useBindlessHeap) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-entities] dx12_scene shared core unavailable (univRootSig=%d bindlessHeap=%d)\n",
                hasUnivRootSig ? 1 : 0, gState.useBindlessHeap ? 1 : 0);
        }
        setErr("dx12_scene shared core unavailable for gpu_entities");
        return false;
    }

    // 1. Persistent ModelPart geometry arena (DEFAULT heap VB + R32_UINT IB)
    uint64_t vbBytes = static_cast<uint64_t>(gState.maxArenaVertices) * sizeof(GpuEntityVertex);
    uint64_t ibBytes = static_cast<uint64_t>(gState.maxArenaIndices) * sizeof(uint32_t);
    gState.vertexArena = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, vbBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_entities_vertex_arena");
    gState.indexArena = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, ibBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_entities_index_arena");
    gState.meshBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(kMaxMeshes) * sizeof(GpuEntityMeshDesc),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_entities_meshes");
    gState.spriteBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT,
        static_cast<uint64_t>(kMaxSprites) * sizeof(GpuEntitySprite),
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_entities_sprites");
    if (!gState.vertexArena || !gState.indexArena || !gState.meshBuf || !gState.spriteBuf) return false;
    gState.meshDescs.assign(static_cast<size_t>(kMaxMeshes), GpuEntityMeshDesc{});
    gState.vertexArenaGpuVa = gState.vertexArena->GetGPUVirtualAddress(); gState.indexArenaGpuVa = gState.indexArena->GetGPUVirtualAddress();
    // Initialize shared sprite slot 0 to identity rect (0, 0, 1, 1).
    {
        const GpuEntitySprite identitySprite{ 0.0f, 0.0f, 1.0f, 1.0f };
        ID3D12Resource* src = nullptr;
        uint64_t srcOff = 0;
        if (stageBytesLocked(&identitySprite, sizeof(identitySprite), 16, src, srcOff)) {
            gState.pendingCopies.push_back({ src, srcOff, gState.spriteBuf.Get(), 0, sizeof(identitySprite) });
        }
    }

    // 2. 1x1 white fallback TEXTURE2D + staging upload buffer (shared from dx12_scene when ready)
    if (gState.useSharedWhiteTex) {
        gState.whiteTex = scene::getWhiteTex();  // AddRef alias; dx12_scene retains ownership
        gState.whiteTexStaging.Reset();
        gState.whiteTexInitPending = false;
    } else {
        D3D12_HEAP_PROPERTIES hp{};
        hp.Type = D3D12_HEAP_TYPE_DEFAULT;
        D3D12_RESOURCE_DESC rd{};
        rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
        rd.Width = 1;
        rd.Height = 1;
        rd.DepthOrArraySize = 1;
        rd.MipLevels = 1;
        rd.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        rd.SampleDesc.Count = 1;
        rd.Flags = D3D12_RESOURCE_FLAG_NONE;
        if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
                D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&gState.whiteTex)))) {
            setErr("Create white fallback texture failed");
            return false;
        }
        gState.whiteTexRowPitch = D3D12_TEXTURE_DATA_PITCH_ALIGNMENT;
        gState.whiteTexStaging = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD,
            gState.whiteTexRowPitch, D3D12_RESOURCE_FLAG_NONE,
            D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_white_staging");
        if (!gState.whiteTexStaging) return false;
        uint8_t* ptr = nullptr;
        D3D12_RANGE noRead{ 0, 0 };
        if (FAILED(gState.whiteTexStaging->Map(0, &noRead, reinterpret_cast<void**>(&ptr))) || !ptr) {
            setErr("Map white fallback staging failed");
            return false;
        }
        const uint32_t whitePixel = 0xFFFFFFFFu;
        std::memcpy(ptr, &whitePixel, sizeof(whitePixel));
        gState.whiteTexStaging->Unmap(0, nullptr);
        gState.whiteTexInitPending = true;
    }

    // 3. Static shadow quad index buffer (0, 1, 2, 0, 2, 3)
    {
        uint64_t shIbBytes = static_cast<uint64_t>(kShadowQuadIndexCount) * sizeof(uint32_t);
        gState.shadowIndexBuf = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, shIbBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_entities_shadow_ib");
        gState.shadowIndexStaging = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, shIbBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_shadow_ib_staging");
        if (!gState.shadowIndexBuf || !gState.shadowIndexStaging) return false;
        uint32_t* dst = nullptr;
        D3D12_RANGE noRead{ 0, 0 };
        if (FAILED(gState.shadowIndexStaging->Map(0, &noRead, reinterpret_cast<void**>(&dst))) || !dst) {
            setErr("Map shadow index staging failed");
            return false;
        }
        const uint32_t quadIdx[kShadowQuadIndexCount] = { 0, 1, 2, 0, 2, 3 };
        std::memcpy(dst, quadIdx, sizeof(quadIdx));
        gState.shadowIndexStaging->Unmap(0, nullptr);
        gState.shadowIndexInitPending = true;
    }

    // 4. 4-slot mapped UPLOAD rings (stagingRing[s] is lazily allocated on first uploadMesh())
    const uint64_t partRingBytes = static_cast<uint64_t>(gState.maxInstances) * sizeof(GpuDynamicPartInstance);
    const uint64_t shadowRingBytes = static_cast<uint64_t>(gState.maxShadows) * sizeof(GpuShadowInstance);
    const uint64_t indirectBytes = static_cast<uint64_t>(gState.maxInstances) * sizeof(GpuEntityDrawCmd);
    D3D12_RANGE noRead{ 0, 0 };
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.stagingRing[s].Reset(); gState.stagingPtr[s] = nullptr;
        gState.partInstanceRing[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, partRingBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_part_ring");
        gState.shadowInstanceRing[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, shadowRingBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_shadow_ring");
        gState.indirectArgRing[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, indirectBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_indirect_ring");
        gState.frameUniformBuf[s] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD,
            static_cast<uint64_t>(kMaxFrameCbvSlots) * sizeof(GpuEntityFrameUniforms),
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_entities_frame_cb");
        if (!gState.partInstanceRing[s] || !gState.shadowInstanceRing[s] ||
            !gState.indirectArgRing[s] || !gState.frameUniformBuf[s]) return false;
        if (FAILED(gState.partInstanceRing[s]->Map(0, &noRead, reinterpret_cast<void**>(&gState.partInstancePtr[s]))) ||
            FAILED(gState.shadowInstanceRing[s]->Map(0, &noRead, reinterpret_cast<void**>(&gState.shadowInstancePtr[s]))) ||
            FAILED(gState.indirectArgRing[s]->Map(0, &noRead, reinterpret_cast<void**>(&gState.indirectArgPtr[s]))) ||
            FAILED(gState.frameUniformBuf[s]->Map(0, &noRead, reinterpret_cast<void**>(&gState.frameUniformPtr[s])))) {
            setErr("Map UPLOAD ring failed"); return false;
        }
        gState.frameUniformGpuVa[s] = gState.frameUniformBuf[s]->GetGPUVirtualAddress();
        gState.stagingCursor[s] = 0; gState.slotPendingFence[s] = 0;
        gState.partInstanceCursor[s] = 0; gState.shadowInstanceCursor[s] = 0;
        gState.indirectArgCursor[s] = 0; gState.frameUniformCursor[s] = 0;
        gState.activeFrameCbvSlot[s] = 0; gState.frameDescCursor[s] = 0;
    }

    // 5. Verify SHADER_VISIBLE descriptor heap (scene bindlessHeap or fallback drawHeap)
    if (gState.useBindlessHeap) {
        if (!scene::getBindlessHeap()) {
            setErr("dx12_scene bindlessHeap not initialized");
            return false;
        }
    } else if (!dc.drawHeap) {
        setErr("Shared drawHeap not initialized");
        return false;
    }

    // Pre-fill ALL 4096 skin slots + frame fallback texture slots with valid 1x1 white TEXTURE2D SRV
    gState.whiteSrvDesc = {};
    gState.whiteSrvDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    gState.whiteSrvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    gState.whiteSrvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    gState.whiteSrvDesc.Texture2D.MipLevels = 1;

    for (UINT i = 0; i < gState.maxSkinSlots; ++i) {
        dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc, descCpu(i));
    }
    for (UINT s = 0; s < kFrameSlots; ++s) {
        for (UINT p = 0; p < kMaxFramePasses; ++p) {
            writeFrameBufferSrvsLocked(dev, s, p);
            UINT base = frameDescBase(s, p);
            dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc, descCpu(base + kDescLightmap));
            dev->CreateShaderResourceView(gState.whiteTex.Get(), &gState.whiteSrvDesc, descCpu(base + kDescShadowTex));
        }
    }

    // 6. Initialize free lists
    gState.vertFreeList.clear();
    gState.vertFreeList.push_back({ 0, gState.maxArenaVertices });
    gState.vertDeferredFrees.clear();
    gState.usedVertices = 0;

    gState.idxFreeList.clear();
    gState.idxFreeList.push_back({ 0, gState.maxArenaIndices });
    gState.idxDeferredFrees.clear();
    gState.usedIndices = 0;

    gState.skins.assign(gState.maxSkinSlots, SkinSlot{});
    gState.skinFreeList.clear();
    gState.skinFreeList.reserve(gState.maxSkinSlots);
    for (int i = static_cast<int>(gState.maxSkinSlots) - 1; i >= 0; --i) {
        gState.skinFreeList.push_back(i);
    }
    gState.deferredSkinFrees.clear();
    gState.viewToSkinSlot.clear();
    gState.pendingSkinTransitions.clear();
    gState.scratchInstances.clear();
    gState.activeSkinCount = 0;

    // 7. Root signature, CommandSignature & PSOs
    if (!createRootSigAndPipelines(dev)) return false;

    gState.ready = true;
    std::fprintf(stderr,
        "[dx12-entities] initialized: maxVerts=%d maxIndices=%d maxInstances=%d maxShadows=%d bindlessSkins=%u bindlessHeap=%s sharedWhiteTex=%s\n",
        gState.maxArenaVertices, gState.maxArenaIndices, gState.maxInstances, gState.maxShadows,
        gState.maxSkinSlots,
        gState.useBindlessHeap ? "true" : "false",
        gState.useSharedWhiteTex ? "true" : "false");
    dbgLogInfo("[gpu_entities] initialized: maxVerts=%d maxIndices=%d maxInstances=%d maxShadows=%d bindlessSkins=%u bindlessHeap=%d sharedWhiteTex=%d",
        gState.maxArenaVertices, gState.maxArenaIndices, gState.maxInstances, gState.maxShadows,
        gState.maxSkinSlots, gState.useBindlessHeap ? 1 : 0, gState.useSharedWhiteTex ? 1 : 0);
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.ready = false;

    for (UINT s = 0; s < kFrameSlots; ++s) {
        if (gState.stagingRing[s] && gState.stagingPtr[s]) { gState.stagingRing[s]->Unmap(0, nullptr); gState.stagingPtr[s] = nullptr; }
        if (gState.partInstanceRing[s] && gState.partInstancePtr[s]) { gState.partInstanceRing[s]->Unmap(0, nullptr); gState.partInstancePtr[s] = nullptr; }
        if (gState.shadowInstanceRing[s] && gState.shadowInstancePtr[s]) { gState.shadowInstanceRing[s]->Unmap(0, nullptr); gState.shadowInstancePtr[s] = nullptr; }
        if (gState.indirectArgRing[s] && gState.indirectArgPtr[s]) { gState.indirectArgRing[s]->Unmap(0, nullptr); gState.indirectArgPtr[s] = nullptr; }
        if (gState.frameUniformBuf[s] && gState.frameUniformPtr[s]) { gState.frameUniformBuf[s]->Unmap(0, nullptr); gState.frameUniformPtr[s] = nullptr; }
        for (auto& ob : gState.overflow[s]) { if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr); }
        gState.overflow[s].clear();
        gState.stagingRing[s].Reset(); gState.partInstanceRing[s].Reset();
        gState.shadowInstanceRing[s].Reset(); gState.indirectArgRing[s].Reset(); gState.frameUniformBuf[s].Reset();
    }
    for (auto& ob : gState.overflowPool) {
        if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
    }
    gState.overflowPool.clear();
    gState.overflowPoolBytes = 0;

    gState.pendingCopies.clear();
    gState.skins.clear();
    gState.skinFreeList.clear();
    gState.deferredSkinFrees.clear();
    gState.viewToSkinSlot.clear();
    gState.pendingSkinTransitions.clear();
    gState.scratchInstances.clear();
    gState.activeSkinCount = 0;
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.partInstanceCursor[s] = 0;
        gState.shadowInstanceCursor[s] = 0;
        gState.indirectArgCursor[s] = 0;
        gState.frameUniformCursor[s] = 0;
        gState.activeFrameCbvSlot[s] = 0;
        gState.frameDescCursor[s] = 0;
        gState.pendingUploadRanges[s].clear();
        for (UINT p = 0; p < kMaxFramePasses; ++p) {
            gState.cachedLightmapCpu[s][p] = 0;
            gState.cachedShadowTexCpu[s][p] = 0;
        }
    }

    gState.vertFreeList.clear();
    gState.vertDeferredFrees.clear();
    gState.idxFreeList.clear();
    gState.idxDeferredFrees.clear();
    gState.usedVertices = 0;
    gState.usedIndices = 0;

    for (int p = 0; p < kPassCount; ++p) {
        for (int d = 0; d < 2; ++d) {
            for (int r = 0; r < 2; ++r) {
                gState.entityPso[p][d][r].Reset();
                gState.entityPullPso[p][d][r].Reset();
            }
        }
    }
    for (int d = 0; d < 2; ++d) {
        for (int r = 0; r < 2; ++r) {
            gState.shadowPso[d][r].Reset();
        }
    }
    gState.cmdSig.Reset();
    gState.rootSig.Reset();
    gState.tier1Mode.store(false, std::memory_order_relaxed);
    gState.maxSkinSlots = kBindlessSkinCount;
    gState.useBindlessHeap = false;
    gState.useSharedWhiteTex = false;
    gState.shadowIndexStaging.Reset(); gState.shadowIndexBuf.Reset();
    gState.whiteTexStaging.Reset(); gState.whiteTex.Reset();
    gState.meshDescs.clear();
    gState.spriteBuf.Reset(); gState.meshBuf.Reset();
    gState.indexArena.Reset(); gState.vertexArena.Reset();
    gState.lastCmdCtx = nullptr;
    gState.lastCmdFence = UINT64_MAX;
    gState.lastCmdSlot = UINT_MAX;
}

bool isReady() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.ready;
}

}  // namespace dx12mc::gpu_entities
