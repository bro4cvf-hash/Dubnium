// GPU-instanced D3D12 particle engine implementation for DirectXmod (MC 26.2).

#include "dx12_gpu_particles_internal.h"

#include "dx12_device.h"
#include "dx12_scene.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace dx12mc::gpu_particles {

State gState;

void shutdownLocked() {
    gState.ready = false;
    gState.cullReady = false;
    for (UINT s = 0; s < kFrameSlots; ++s) {
        if (gState.instanceBuf[s] && gState.instancePtr[s]) {
            gState.instanceBuf[s]->Unmap(0, nullptr);
        }
        gState.instancePtr[s] = nullptr;
        gState.instanceBuf[s].Reset();

        if (gState.frameUniformBuf[s] && gState.frameUniformPtr[s]) {
            gState.frameUniformBuf[s]->Unmap(0, nullptr);
        }
        gState.frameUniformPtr[s] = nullptr;
        gState.frameUniformBuf[s].Reset();
        gState.frameUniformGpuVa[s] = 0;

        gState.culledInstanceBuf[s].Reset();
        gState.culledBufState[s] = D3D12_RESOURCE_STATE_COMMON;
        gState.indirectArgsBuf[s].Reset();
        gState.indirectArgsState[s] = D3D12_RESOURCE_STATE_COMMON;

        gState.batchCursor[s] = 0;
        gState.instanceCursor[s] = 0;
        gState.frameCbvCursor[s] = 0;
        gState.activeFrameCbvSlot[s] = 0;
        gState.pendingIndirectRanges[s].clear();
        for (UINT b = 0; b < kMaxBatchesPerFrame; ++b) {
            gState.cachedHiZTex[s][b] = nullptr;
            gState.cachedHiZMipCount[s][b] = 0;
            gState.cachedAtlasCpu[s][b] = 0;
            gState.cachedLightmapCpu[s][b] = 0;
            gState.cachedDrawInstRes[s][b] = nullptr;
            gState.cachedDrawInstOff[s][b] = UINT32_MAX;
            gState.cachedDrawInstCnt[s][b] = 0;
            gState.cachedCullInOff[s][b] = UINT32_MAX;
            gState.cachedCullInCnt[s][b] = 0;
            gState.cachedCullOutOff[s][b] = UINT32_MAX;
            gState.cachedCullOutCnt[s][b] = 0;
            gState.cachedArgsElemOff[s][b] = UINT64_MAX;
        }
    }

    gState.gpuCullMinParticles = kMinParticlesForGpuCull;

    gState.zeroArgsBuf.Reset();
    gState.cullCmdSig.Reset();
    gState.cullPso.Reset();
    gState.cullRootSig.Reset();
    gState.lastCullDispatchCount.store(0, std::memory_order_relaxed);

    for (int t = 0; t < 2; ++t) {
        for (int hd = 0; hd < 2; ++hd) {
            for (int rz = 0; rz < 2; ++rz) {
                gState.psos[t][hd][rz].Reset();
            }
        }
    }

    gState.whiteTex.Reset();

    gState.rootSig.Reset();
    gState.frameSlot = 0;
    gState.lastFrameFlags = 0;
    gState.hasFrameUniforms = false;
}

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(uint32_t maxParticlesPerFrame) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device is not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    const bool lowVram = dc.dedicatedVramBytes > 0 && dc.dedicatedVramBytes <= (2560ull * 1024 * 1024);
    gState.maxParticlesPerFrame = (maxParticlesPerFrame > 0)
        ? maxParticlesPerFrame
        : (lowVram ? kDefaultMaxParticlesPerFrame / 2 : kDefaultMaxParticlesPerFrame);
    gState.lastError.clear();

    // 1. Require dx12_scene universal root signature, bindlessHeap, and shared whiteTex.
    if (!scene::ensureSharedCore() || !scene::getBindlessHeap() ||
        !scene::getUniversalRootSignature() || !scene::getWhiteTex()) {
        static bool sWarned = false;
        if (!sWarned) {
            sWarned = true;
            fprintf(stderr, "[dx12-particles] dx12_scene shared core unavailable\n");
        }
        setErr("dx12_scene shared core unavailable for gpu_particles");
        return false;
    }

    // 2. Root signature & PSO matrix
    if (!createRootSignatureLocked(dev) || !createPsosLocked(dev)) {
        shutdownLocked();
        return false;
    }

    // 3. Per-frame UPLOAD buffers (instance ring + frame CBV ring)
    const UINT64 instBytes = static_cast<UINT64>(gState.maxParticlesPerFrame) * sizeof(GpuParticleInstance);
    const UINT64 cbvBytes = static_cast<UINT64>(kMaxFrameCbvSlots) * sizeof(GpuParticleFrameUniforms);

    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.instanceBuf[s] = createUploadBuffer(dev, instBytes);
        if (!gState.instanceBuf[s]) {
            setErr("Failed to create gpu_particles instance upload buffer");
            shutdownLocked();
            return false;
        }
        void* mapped = nullptr;
        D3D12_RANGE readRange{ 0, 0 };
        if (FAILED(gState.instanceBuf[s]->Map(0, &readRange, &mapped)) || !mapped) {
            setErr("Failed to map gpu_particles instance upload buffer");
            shutdownLocked();
            return false;
        }
        gState.instancePtr[s] = static_cast<GpuParticleInstance*>(mapped);

        gState.frameUniformBuf[s] = createUploadBuffer(dev, cbvBytes);
        if (!gState.frameUniformBuf[s]) {
            setErr("Failed to create gpu_particles frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        void* cbvMapped = nullptr;
        if (FAILED(gState.frameUniformBuf[s]->Map(0, &readRange, &cbvMapped)) || !cbvMapped) {
            setErr("Failed to map gpu_particles frame uniform upload buffer");
            shutdownLocked();
            return false;
        }
        gState.frameUniformPtr[s] = static_cast<uint8_t*>(cbvMapped);
        gState.frameUniformGpuVa[s] = gState.frameUniformBuf[s]->GetGPUVirtualAddress();
        std::memset(gState.frameUniformPtr[s], 0, static_cast<size_t>(cbvBytes));
        for (UINT b = 0; b < kMaxBatchesPerFrame; ++b) {
            gState.cachedDrawInstRes[s][b] = nullptr;
            gState.cachedDrawInstOff[s][b] = UINT32_MAX;
            gState.cachedDrawInstCnt[s][b] = 0;
            gState.cachedCullInOff[s][b] = UINT32_MAX;
            gState.cachedCullInCnt[s][b] = 0;
            gState.cachedCullOutOff[s][b] = UINT32_MAX;
            gState.cachedCullOutCnt[s][b] = 0;
            gState.cachedArgsElemOff[s][b] = UINT64_MAX;
        }
    }

    // 4. 1x1 white fallback Texture2D (alias dx12_scene shared whiteTex)
    gState.whiteTex = scene::getWhiteTex();  // AddRef alias; dx12_scene retains ownership

    gState.whiteSrvDesc = {};
    gState.whiteSrvDesc.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    gState.whiteSrvDesc.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
    gState.whiteSrvDesc.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
    gState.whiteSrvDesc.Texture2D.MipLevels = 1;

    // 5. Optional GPU Hi-Z occlusion culling pipeline (non-fatal if unavailable)
    const char* cullEnv = std::getenv("DX12_PARTICLE_GPU_CULL");
    gState.cullEnvDisabled = (cullEnv && cullEnv[0] == '0');
    gState.gpuCullMinParticles = kMinParticlesForGpuCull;
    if (const char* minEnv = std::getenv("DX12_PARTICLE_GPU_CULL_MIN")) {
        long parsed = std::strtol(minEnv, nullptr, 10);
        if (parsed > 0) {
            gState.gpuCullMinParticles = static_cast<uint32_t>(parsed);
        }
    }
    createCullPipelineLocked(dev);

    gState.ready = true;
    static bool sLoggedInit = false;
    if (!sLoggedInit) {
        sLoggedInit = true;
        std::fprintf(stderr,
            "[dx12-particles] initialized: univRootSig=1 bindlessHeap=1 sharedWhiteTex=1 base=%u cullBase=%u\n",
            scene::kBindlessParticlesBase,
            scene::kBindlessParticlesCullBase);
    }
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
    gState.hasFrameUniforms = false;
    gState.pendingIndirectRanges[s].clear();
    gState.lastCullDispatchCount.store(0, std::memory_order_relaxed);
}

bool setFrameUniforms(CommandContext* /*ctx*/, const GpuParticleFrameUniforms& u) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready) return false;

    UINT slot = gState.frameSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;

    UINT cbvSlot = gState.frameCbvCursor[slot];
    if (cbvSlot >= kMaxFrameCbvSlots) {
        setErr("gpu_particles frame CBV ring exhausted");
        return false;
    }
    gState.frameCbvCursor[slot] = cbvSlot + 1;
    gState.activeFrameCbvSlot[slot] = cbvSlot;

    uint8_t* dst = gState.frameUniformPtr[slot] +
        static_cast<size_t>(cbvSlot) * sizeof(GpuParticleFrameUniforms);
    std::memcpy(dst, &u, sizeof(GpuParticleFrameUniforms));
    gState.lastFrameFlags = u.flags;
    gState.hasFrameUniforms = true;
    return true;
}

uint64_t getLastCullDispatchCount() {
    return gState.lastCullDispatchCount.load(std::memory_order_relaxed);
}

}  // namespace dx12mc::gpu_particles
