#pragma once

// Internal state and shared helpers for dx12_gpu_particles TUs.

#include "dx12_gpu_particles.h"
#include "dx12_pending_ranges.h"

#include <wrl/client.h>

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>

namespace dx12mc::gpu_particles {

using Microsoft::WRL::ComPtr;

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------

inline constexpr UINT kFrameSlots = 4;
inline constexpr UINT kMaxBatchesPerFrame = 16;
inline constexpr UINT kDescStride = 4;  // t0=instances, t1=atlas, t2=lightmap, slot3=spare
inline constexpr UINT kTotalDescCount = kFrameSlots * kMaxBatchesPerFrame * kDescStride;  // 192
inline constexpr UINT kMaxFrameCbvSlots = 64;

inline constexpr UINT kDescInstances = 0;  // t0
inline constexpr UINT kDescAtlas     = 1;  // t1
inline constexpr UINT kDescLightmap  = 2;  // t2

inline constexpr uint32_t kMinParticlesForGpuCull = 4096;
inline constexpr UINT64 kIndirectArgsStride = 256;  // 256B-aligned D3D12_DRAW_ARGUMENTS slot per batch

// ---------------------------------------------------------------------------
// Internal State
// ---------------------------------------------------------------------------

struct State {
    std::mutex mutex;
    bool ready = false;
    std::string lastError;

    uint32_t maxParticlesPerFrame = kDefaultMaxParticlesPerFrame;
    UINT frameSlot = 0;

    UINT batchCursor[kFrameSlots] = {};
    uint32_t instanceCursor[kFrameSlots] = {};
    UINT frameCbvCursor[kFrameSlots] = {};
    UINT activeFrameCbvSlot[kFrameSlots] = {};
    uint32_t lastFrameFlags = 0;
    bool hasFrameUniforms = false;

    ComPtr<ID3D12RootSignature> rootSig;
    // [translucent: 0=opaqueCutout, 1=translucent][hasDepth: 0,1][revZ: 0,1]
    ComPtr<ID3D12PipelineState> psos[2][2][2];

    // Optional GPU Hi-Z occlusion culling pipeline (cs_5_1) & indirect draw resources
    bool cullEnvDisabled = false;
    uint32_t gpuCullMinParticles = kMinParticlesForGpuCull;
    bool cullReady = false;
    ID3D12Resource* cachedHiZTex[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedHiZMipCount[kFrameSlots][kMaxBatchesPerFrame] = {};
    // 0 = uninitialized, 1 = white fallback SRV, otherwise source cpuHandle.ptr.
    uint64_t cachedAtlasCpu[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint64_t cachedLightmapCpu[kFrameSlots][kMaxBatchesPerFrame] = {};
    ID3D12Resource* cachedDrawInstRes[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedDrawInstOff[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedDrawInstCnt[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedCullInOff[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedCullInCnt[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedCullOutOff[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedCullOutCnt[kFrameSlots][kMaxBatchesPerFrame] = {};
    UINT64 cachedArgsElemOff[kFrameSlots][kMaxBatchesPerFrame] = {};
    PendingRanges pendingIndirectRanges[kFrameSlots];
    ComPtr<ID3D12RootSignature> cullRootSig;
    ComPtr<ID3D12PipelineState> cullPso;
    ComPtr<ID3D12CommandSignature> cullCmdSig;
    ComPtr<ID3D12Resource> zeroArgsBuf;  // 16B UPLOAD: {6, 0, 0, 0}
    ComPtr<ID3D12Resource> culledInstanceBuf[kFrameSlots];
    D3D12_RESOURCE_STATES culledBufState[kFrameSlots] = {};
    ComPtr<ID3D12Resource> indirectArgsBuf[kFrameSlots];
    D3D12_RESOURCE_STATES indirectArgsState[kFrameSlots] = {};
    std::atomic<uint64_t> lastCullDispatchCount{ 0 };

    ComPtr<ID3D12Resource> instanceBuf[kFrameSlots];
    GpuParticleInstance* instancePtr[kFrameSlots] = {};

    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};
    D3D12_GPU_VIRTUAL_ADDRESS frameUniformGpuVa[kFrameSlots] = {};

    // 1x1 white fallback Texture2D (AddRef alias of dx12_scene shared whiteTex)
    ComPtr<ID3D12Resource> whiteTex;
    D3D12_SHADER_RESOURCE_VIEW_DESC whiteSrvDesc{};
};

extern State gState;

void setErr(const std::string& msg);
ComPtr<ID3D12Resource> createUploadBuffer(ID3D12Device* dev, UINT64 byteSize);
ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label);
D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index);
D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index);
D3D12_CPU_DESCRIPTOR_HANDLE cullDescCpu(UINT index);
D3D12_GPU_DESCRIPTOR_HANDLE cullDescGpu(UINT index);
UINT batchDescBase(UINT slot, UINT batchIdx);
void ensureWhiteTexUploadedLocked(CommandContext* ctx);
bool createRootSignatureLocked(ID3D12Device* dev);
bool createPsosLocked(ID3D12Device* dev);
ComPtr<ID3D12Resource> createDefaultUavBuffer(ID3D12Device* dev, UINT64 byteSize);
bool createCullPipelineLocked(ID3D12Device* dev);
void shutdownLocked();

}  // namespace dx12mc::gpu_particles
