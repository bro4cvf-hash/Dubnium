// GPU compute animated-texture atlas updater implementation for DirectXmod (MC 26.2).

#include "dx12_gpu_anim_tex_internal.h"
#include "dx12_gpu_anim_tex_shaders.h"

#include "dx12_device.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <cstdio>
#include <cstring>

namespace dx12mc::gpu_anim_tex {

State gState;

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxUpdatesPerDispatch) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) {
        return true;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();
    const bool tier1 = (dc.resourceBindingTier == D3D12_RESOURCE_BINDING_TIER_1);
    gState.tier1 = tier1;
    gState.bindlessCapacity = tier1 ? kTier1BindlessCount : kBindlessCount;

    gState.maxUpdatesPerDispatch = (maxUpdatesPerDispatch > 0)
        ? maxUpdatesPerDispatch
        : kDefaultMaxUpdatesPerDispatch;
    gState.maxUpdatesPerFrame = gState.maxUpdatesPerDispatch * kMaxDispatchesPerFrame;

    // 1. Bindless descriptor heap & universal root signature from dx12_scene shared core.
    // Lazily initialize ONLY the shared core so title-screen anim-tex shares v1.1 root sig & heap.
    if (!scene::ensureSharedCore() || !scene::getBindlessHeap() || !scene::getUniversalRootSignature()) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-anim-tex] dx12_scene shared core unavailable\n");
        }
        setErr("dx12_scene shared core unavailable for GPU anim tex");
        return false;
    }
    writeNullBindlessDescriptorsLocked(dev);

    // 2. Root signature: alias universal RS v1.1 (DESCRIPTORS_VOLATILE on Root 4 t0.., space1)
    //    to eliminate static null-SRV caching that turned lava black.
    gState.rootSig = scene::getUniversalRootSignature();  // AddRef alias; dx12_scene retains ownership

    // 3. Compile compute shaders (cs_5_1) and create interpolated + step PSOs
    const D3D_SHADER_MACRO tier1Defines[] = {
        { "ANIM_TEX_FRAME_SLOTS", "128" },
        { nullptr, nullptr }
    };
    const D3D_SHADER_MACRO* shaderDefines = tier1 ? tier1Defines : nullptr;
    const uint32_t psoVariant = tier1 ? 1u : 0u;
    std::string shaderErr;
    ComPtr<ID3DBlob> csBlob = gpu_d3d::compileShader(kAnimTexShaderSrc, "CSMain", "cs_5_1",
        tier1 ? "gpu_anim_tex_v3_t1.hlsl" : "gpu_anim_tex_v3.hlsl", shaderDefines, &shaderErr);
    if (!csBlob) {
        if (!shaderErr.empty()) setErr(shaderErr);
        return false;
    }

    D3D12_COMPUTE_PIPELINE_STATE_DESC psd{};
    psd.pRootSignature = gState.rootSig.Get();
    psd.CS = { csBlob->GetBufferPointer(), csBlob->GetBufferSize() };
    const char* rsId = tier1 ? "gpu_anim_tex_v3_t1" : "gpu_anim_tex_v3";
    const psocache::Key128 psoKey = psocache::computeComputePsoKey(
        psd, rsId, std::strlen(rsId), psoVariant);
    if (FAILED(psocache::getOrCreateComputePso(dev, psoKey, psd, IID_PPV_ARGS(&gState.pso)))) {
        setErr("Failed to create GPU anim tex compute PSO");
        return false;
    }

    shaderErr.clear();
    ComPtr<ID3DBlob> csStepBlob = gpu_d3d::compileShader(kAnimTexShaderSrc, "CSMainStep", "cs_5_1",
        tier1 ? "gpu_anim_tex_step_v3_t1.hlsl" : "gpu_anim_tex_step_v3.hlsl", shaderDefines, &shaderErr);
    if (!csStepBlob && !shaderErr.empty()) {
        setErr(shaderErr);
    }
    if (csStepBlob) {
        D3D12_COMPUTE_PIPELINE_STATE_DESC psdStep{};
        psdStep.pRootSignature = gState.rootSig.Get();
        psdStep.CS = { csStepBlob->GetBufferPointer(), csStepBlob->GetBufferSize() };
        const char* rsStepId = tier1 ? "gpu_anim_tex_step_v3_t1" : "gpu_anim_tex_step_v3";
        const psocache::Key128 psoStepKey = psocache::computeComputePsoKey(
            psdStep, rsStepId, std::strlen(rsStepId), psoVariant);
        if (FAILED(psocache::getOrCreateComputePso(dev, psoStepKey, psdStep, IID_PPV_ARGS(&gState.psoStep)))) {
            gState.psoStep.Reset();
        }
    }

    // 4. Create 3-slot mapped UPLOAD ring buffers for AnimSpriteUpdate records
    UINT64 bufBytes = static_cast<UINT64>(gState.maxUpdatesPerFrame) * sizeof(AnimSpriteUpdate);
    for (UINT i = 0; i < kFrameSlots; ++i) {
        gState.updateBuf[i] = gpu_d3d::createUploadBuffer(dev, bufBytes, "gpu_anim_tex_updates");
        if (!gState.updateBuf[i]) {
            setErr("Failed to create GPU anim tex upload buffer");
            return false;
        }
        void* mapped = nullptr;
        D3D12_RANGE readRange{ 0, 0 };
        if (FAILED(gState.updateBuf[i]->Map(0, &readRange, &mapped)) || !mapped) {
            setErr("Failed to map GPU anim tex upload buffer");
            return false;
        }
        gState.updatePtr[i] = static_cast<AnimSpriteUpdate*>(mapped);
    }

    gState.frames.resize(gState.bindlessCapacity);
    gState.resToSlot.clear();
    gState.nextFreeSlot = 0;
    gState.lastCmdCtx = nullptr;
    gState.lastCmdFence = UINT64_MAX;
    gState.lastCmdSlot = UINT_MAX;
    for (UINT i = 0; i < kFrameSlots; ++i) {
        gState.dispatchCursor[i] = 0;
        gState.updateCursor[i] = 0;
    }
    std::memset(gState.srvDescCache, 0, sizeof(gState.srvDescCache));
    std::memset(gState.uavDescCache, 0, sizeof(gState.uavDescCache));
    std::memset(gState.seenSlotGen, 0, sizeof(gState.seenSlotGen));
    gState.curBarrierGen = 0;
    gState.scratchUpdates.clear();

    gState.ready = true;
    static bool sLoggedInit = false;
    if (!sLoggedInit) {
        sLoggedInit = true;
        std::fprintf(stderr,
            "[dx12-anim-tex] initialized: univRootSig=1 bindlessHeap=1 sharedWhiteTex=n/a tier1=%d slots=%u framesBase=%u frameBase=%u\n",
            gState.tier1 ? 1 : 0,
            gState.bindlessCapacity,
            scene::kBindlessAnimTexBase,
            scene::kBindlessAnimTexFrameBase);
    }
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.ready = false;
    gState.tier1 = false;
    gState.bindlessCapacity = kBindlessCount;

    for (UINT i = 0; i < kFrameSlots; ++i) {
        if (gState.updateBuf[i] && gState.updatePtr[i]) {
            gState.updateBuf[i]->Unmap(0, nullptr);
        }
        gState.updatePtr[i] = nullptr;
        gState.updateBuf[i].Reset();
        gState.dispatchCursor[i] = 0;
        gState.updateCursor[i] = 0;
    }

    gState.frames.clear();
    gState.resToSlot.clear();
    gState.deferredFrees.clear();
    gState.nextFreeSlot = 0;
    gState.pendingClear = false;
    gState.cacheGen++;
    gState.lastDispatchFence = 0;

    gState.batchActive = false;
    gState.batchCmdCtx = nullptr;
    gState.batchCmdFence = UINT64_MAX;
    gState.batchCmdSlot = UINT_MAX;
    gState.batchAtlasRes = nullptr;
    gState.cachedAtlasRes = nullptr;
    gState.cachedAtlasDesc = {};
    std::memset(gState.srvDescCache, 0, sizeof(gState.srvDescCache));
    std::memset(gState.uavDescCache, 0, sizeof(gState.uavDescCache));
    std::memset(gState.seenSlotGen, 0, sizeof(gState.seenSlotGen));
    gState.curBarrierGen = 0;
    gState.scratchUpdates.clear();

    gState.psoStep.Reset();
    gState.pso.Reset();
    gState.rootSig.Reset();
    gState.lastCmdCtx = nullptr;
    gState.lastCmdFence = UINT64_MAX;
    gState.lastCmdSlot = UINT_MAX;
}

bool isReady() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.ready;
}

uint32_t registerFrameTex(Dx12Object* texView) {
    if (!texView || texView->cpuHandle.ptr == 0) {
        return UINT32_MAX;
    }

    ID3D12Resource* res = nullptr;
    if (texView->sourceTexture && texView->sourceTexture->resource) {
        res = texView->sourceTexture->resource.Get();
    } else if (texView->resource) {
        res = texView->resource.Get();
    }
    if (!res) {
        return UINT32_MAX;
    }

    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) {
        return UINT32_MAX;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        return UINT32_MAX;
    }

    reclaimDeferredFreesLocked();
    maybeExecutePendingClearLocked();
    if (gState.pendingClear) {
        // Defer registration until the pending clear completes so callers never
        // cache old slot indices that are about to be wiped.
        return UINT32_MAX;
    }

    auto it = gState.resToSlot.find(res);
    if (it != gState.resToSlot.end()) {
        return it->second;
    }

    if (gState.nextFreeSlot >= gState.bindlessCapacity) {
        setErr(gState.tier1
            ? "Bindless animated frame table full (Tier 1: 128 slots)"
            : "Bindless animated frame table full (1024 slots)");
        return UINT32_MAX;
    }

    uint32_t slot = gState.nextFreeSlot++;
    dc.device->CopyDescriptorsSimple(
        1,
        descCpu(kBindlessBase + slot),
        texView->cpuHandle,
        D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);

    FrameSlotEntry& entry = gState.frames[slot];
    entry.retainedResource = res;
    entry.resource = res;
    entry.inUse = true;

    gState.resToSlot.emplace(res, slot);
    return slot;
}

void clearFrameCache() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) {
        gState.frames.clear();
        gState.resToSlot.clear();
        gState.deferredFrees.clear();
        gState.nextFreeSlot = 0;
        gState.pendingClear = false;
        gState.cacheGen++;
        gState.lastDispatchFence = 0;
        return;
    }

    // Defer clearing bindless slots until no command list is open and all prior
    // GPU dispatches referencing these slots have completed.
    gState.pendingClear = true;
    maybeExecutePendingClearLocked();
}

uint64_t getCacheGeneration() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return gState.cacheGen;
}

}  // namespace dx12mc::gpu_anim_tex
