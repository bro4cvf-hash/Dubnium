#pragma once

#include "dx12_gpu_anim_tex.h"

#include <d3d12.h>
#include <wrl/client.h>

#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace dx12mc::gpu_anim_tex {

using Microsoft::WRL::ComPtr;

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------

static constexpr UINT kFrameSlots = 4;
static constexpr UINT kMaxDispatchesPerFrame = 16;
static constexpr UINT kBindlessBase = 0;
static constexpr UINT kBindlessCount = kMaxBindlessFrames;  // 1024 [0..1023]
static constexpr UINT kTier1BindlessCount = 128;          // Tier 1 hardware cap [0..127]
static constexpr UINT kDynDescBase = kBindlessBase + kBindlessCount;
static constexpr UINT kDynDescStride = 2;  // +0 = gUpdates SRV (t0), +1 = gAtlasMip UAV (u0)
static constexpr UINT kTotalDescCount =
    kDynDescBase + kFrameSlots * kMaxDispatchesPerFrame * kDynDescStride;  // 1120

// ---------------------------------------------------------------------------
// Internal State
// ---------------------------------------------------------------------------

struct FrameSlotEntry {
    ComPtr<ID3D12Resource> retainedResource;
    ID3D12Resource* resource = nullptr;
    bool inUse = false;
};

struct DeferredFree {
    uint64_t fenceValue = 0;
    ComPtr<ID3D12Resource> resource;
};

struct CachedSrvDesc {
    ID3D12Resource* buffer = nullptr;
    uint32_t firstElement = 0;
    uint32_t numElements = 0;
    bool valid = false;
};

struct CachedUavDesc {
    ID3D12Resource* resource = nullptr;
    uint32_t mipLevel = 0;
    DXGI_FORMAT format = DXGI_FORMAT_UNKNOWN;
    bool valid = false;
};

struct UploadBatchStats {
    uint32_t maxTileW = 1;
    uint32_t maxTileH = 1;
    uint32_t smallCount = 0;
    uint32_t largeCount = 0;
    uint32_t smallMaxW = 1;
    uint32_t smallMaxH = 1;
    uint32_t largeMaxW = 1;
    uint32_t largeMaxH = 1;
    uint32_t interpCount = 0;
    bool interpPrefixContiguous = true;
    bool splitTileSizes = false;
    uint32_t baseUpdate = 0;
};

struct State {
    std::mutex mutex;
    bool ready = false;
    bool tier1 = false;
    uint32_t bindlessCapacity = kBindlessCount;
    std::string lastError;

    uint32_t maxUpdatesPerDispatch = kDefaultMaxUpdatesPerDispatch;
    uint32_t maxUpdatesPerFrame = kDefaultMaxUpdatesPerDispatch * kMaxDispatchesPerFrame;

    CommandContext* lastCmdCtx = nullptr;
    uint64_t lastCmdFence = UINT64_MAX;
    UINT lastCmdSlot = UINT_MAX;

    UINT dispatchCursor[kFrameSlots] = {};
    uint32_t updateCursor[kFrameSlots] = {};

    // Per-(slot, dispatchIdx) persistent descriptor metadata caches (fence-safe).
    CachedSrvDesc srvDescCache[kFrameSlots][kMaxDispatchesPerFrame] = {};
    CachedUavDesc uavDescCache[kFrameSlots][kMaxDispatchesPerFrame] = {};

    // Generation-stamped source barrier dedup array (zero allocations).
    uint32_t seenSlotGen[kMaxBindlessFrames] = {};
    uint32_t curBarrierGen = 0;

    // Reusable scratch buffer for mixed-tile-size partitioning.
    std::vector<AnimSpriteUpdate> scratchUpdates;

    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12PipelineState> pso;
    ComPtr<ID3D12PipelineState> psoStep;

    ComPtr<ID3D12Resource> updateBuf[kFrameSlots];
    AnimSpriteUpdate* updatePtr[kFrameSlots] = {};

    // Bindless frame cache keyed by ID3D12Resource*.
    std::vector<FrameSlotEntry> frames;
    std::unordered_map<ID3D12Resource*, uint32_t> resToSlot;
    uint32_t nextFreeSlot = 0;
    std::vector<DeferredFree> deferredFrees;
    bool pendingClear = false;
    uint64_t cacheGen = 1;
    uint64_t lastDispatchFence = 0;

    // Multi-mip batch tracking for collapsing atlas barriers & state binds.
    bool batchActive = false;
    CommandContext* batchCmdCtx = nullptr;
    uint64_t batchCmdFence = UINT64_MAX;
    UINT batchCmdSlot = UINT_MAX;
    ID3D12Resource* batchAtlasRes = nullptr;
    ID3D12Resource* cachedAtlasRes = nullptr;
    D3D12_RESOURCE_DESC cachedAtlasDesc{};
};

extern State gState;

void setErr(const std::string& msg);
D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index);
D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index);
UINT dynDescIndex(UINT slot, UINT dispatchIdx, UINT offset);
ComPtr<ID3D12Resource> createUploadBuffer(ID3D12Device* dev, UINT64 byteSize);
ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label, const D3D_SHADER_MACRO* defines = nullptr);
DXGI_FORMAT uavFormatFor(DXGI_FORMAT fmt);
bool isSrgbFormat(DXGI_FORMAT fmt);
void writeNullBindlessDescriptorsLocked(ID3D12Device* dev);
void reclaimDeferredFreesLocked();
void maybeExecutePendingClearLocked();
void syncCommandListGenerationLocked(CommandContext* ctx);
UploadBatchStats inspectAndUploadUpdatesLocked(UINT slot, const AnimSpriteUpdate* updates,
    uint32_t count);
void emitAtlasFinalizeBarrierLocked(CommandContext* ctx, ID3D12Resource* atlasRes);

}  // namespace dx12mc::gpu_anim_tex
