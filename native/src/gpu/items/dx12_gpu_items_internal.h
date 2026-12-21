#pragma once

// Internal state and shared helpers for dx12_gpu_items TUs.

#include "dx12_gpu_items.h"
#include "dx12_pending_ranges.h"
#include "dx12_scene.h"

#include <wrl/client.h>

#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace dx12mc::gpu_items {

using Microsoft::WRL::ComPtr;

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------

inline constexpr UINT kFrameSlots = 4;
inline constexpr UINT kStagingSlotBytes = 4 * 1024 * 1024;  // 4 MB per staging slot
inline constexpr uint64_t kOverflowPoolMaxBytes = 32ull * 1024 * 1024;  // 32 MB pooled overflow cap
inline constexpr UINT kMaxBatchesPerFrame = 32;
inline constexpr UINT kDescStride = 8;  // t0=instances, t1=verts, t2=indices, t3=atlas/glint, t4=lightmap
inline constexpr UINT kTotalDescCount = kFrameSlots * kMaxBatchesPerFrame * kDescStride;  // 1024
static_assert(kTotalDescCount <= scene::kBindlessItemsCount, "gpu_items exceeds scene bindlessHeap partition");
inline constexpr UINT kMaxFrameCbvSlots = 32;

inline constexpr UINT kDescInstances = 0;  // t0
inline constexpr UINT kDescVertices  = 1;  // t1
inline constexpr UINT kDescIndices   = 2;  // t2
inline constexpr UINT kDescAtlas     = 3;  // t3
inline constexpr UINT kDescLightmap  = 4;  // t4

inline constexpr int kPassCount = 4;

// Vertex-pulling bucket limits (indices per item instance)
inline constexpr uint32_t kPullBucket36  = 36;
inline constexpr uint32_t kPullBucket96  = 96;
inline constexpr uint32_t kPullBucket256 = 256;

// Combined read states so vertex-pulling (SRV) and mega-item fallback (IA) share zero barriers.
inline constexpr D3D12_RESOURCE_STATES kVertexArenaReadState =
    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE |
    D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER;
inline constexpr D3D12_RESOURCE_STATES kIndexArenaReadState =
    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE |
    D3D12_RESOURCE_STATE_INDEX_BUFFER;

// ---------------------------------------------------------------------------
// Internal Types & State
// ---------------------------------------------------------------------------

struct FreeBlock {
    uint32_t offset = 0;
    uint32_t count = 0;
};

struct DeferredRangeFree {
    uint64_t fenceValue = 0;
    uint32_t offset = 0;
    uint32_t count = 0;
};

struct PendingCopy {
    ID3D12Resource* src = nullptr;
    uint64_t srcOffset = 0;
    ID3D12Resource* dst = nullptr;
    uint64_t dstOffset = 0;
    uint64_t byteCount = 0;
};

struct OverflowBuffer {
    ComPtr<ID3D12Resource> res;
    void* mapped = nullptr;
    uint64_t size = 0;
};

struct State {
    std::mutex mutex;
    bool ready = false;
    std::string lastError;

    uint32_t maxVerts = kDefaultMaxVerts;
    uint32_t maxIndices = kDefaultMaxIndices;
    uint32_t maxInstances = kDefaultMaxInstances;

    UINT frameSlot = 0;
    uint64_t slotPendingFence[kFrameSlots] = {};

    // Persistent geometry arena (DEFAULT heap)
    ComPtr<ID3D12Resource> vertexArena;
    ComPtr<ID3D12Resource> indexArena;
    D3D12_GPU_VIRTUAL_ADDRESS vertexArenaGpuVa = 0;
    D3D12_GPU_VIRTUAL_ADDRESS indexArenaGpuVa = 0;
    D3D12_RESOURCE_STATES vertexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES indexState = D3D12_RESOURCE_STATE_COMMON;
    std::vector<FreeBlock> vertFreeList;
    std::vector<FreeBlock> idxFreeList;
    std::vector<DeferredRangeFree> vertDeferredFrees;
    std::vector<DeferredRangeFree> idxDeferredFrees;
    uint32_t usedVerts = 0;
    uint32_t usedIndices = 0;

    // 3-slot upload staging ring for mesh uploads
    ComPtr<ID3D12Resource> stagingRing[kFrameSlots];
    uint8_t* stagingPtr[kFrameSlots] = {};
    uint64_t stagingCursor[kFrameSlots] = {};
    std::vector<OverflowBuffer> overflow[kFrameSlots];
    std::vector<OverflowBuffer> overflowPool;
    uint64_t overflowPoolBytes = 0;
    std::vector<PendingCopy> pendingCopies;

    // Per-frame instance & CBV rings
    ComPtr<ID3D12Resource> instanceBuf[kFrameSlots];
    GpuItemInstance* instancePtr[kFrameSlots] = {};
    uint32_t instanceCursor[kFrameSlots] = {};

    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};
    D3D12_GPU_VIRTUAL_ADDRESS frameUniformGpuVa[kFrameSlots] = {};
    UINT frameCbvCursor[kFrameSlots] = {};
    UINT activeFrameCbvSlot[kFrameSlots] = {};
    uint32_t lastFrameFlags = 0;

    // Batch descriptor cursor
    UINT batchCursor[kFrameSlots] = {};
    // 0 = uninitialized, 1 = white fallback SRV, otherwise source cpuHandle.ptr.
    uint64_t cachedAtlasCpu[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint64_t cachedLightmapCpu[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedInstOff[kFrameSlots][kMaxBatchesPerFrame] = {};
    uint32_t cachedInstCnt[kFrameSlots][kMaxBatchesPerFrame] = {};
    PendingRanges pendingUploadRanges[kFrameSlots];

    // Reusable CPU scratch vectors for bucketing outside write-combined UPLOAD memory
    std::vector<GpuItemInstance> bucket36;
    std::vector<GpuItemInstance> bucket96;
    std::vector<GpuItemInstance> bucket256;
    std::vector<GpuItemInstance> bucketMega;

    // Root signature & PSO matrix
    ComPtr<ID3D12RootSignature> rootSig;
    // [pass: 0=opaque,1=cutout,2=translucent,3=glint][hasDepth: 0,1][revZ: 0,1][mode: 0=pull,1=mega]
    ComPtr<ID3D12PipelineState> psos[kPassCount][2][2][2];

    // 1x1 white fallback Texture2D (AddRef alias of dx12_scene shared whiteTex)
    ComPtr<ID3D12Resource> whiteTex;
    D3D12_SHADER_RESOURCE_VIEW_DESC whiteSrvDesc{};
};

extern State gState;

void setErr(const std::string& msg);
uint64_t alignUp(uint64_t v, uint64_t a);
void normalizeVec3(float v[3]);
ComPtr<ID3D12Resource> createBuffer(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
                                    UINT64 byteSize, D3D12_RESOURCE_STATES initState);
ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
                               const char* label);
D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index);
D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index);
bool ensureItemsHeapBound(CommandContext* ctx);
UINT batchDescBase(UINT slot, UINT batchIdx);
void ensureWhiteTexUploadedLocked(CommandContext* ctx);

void coalesceFreeList(std::vector<FreeBlock>& list);
void reclaimRangeFreesLocked(std::vector<FreeBlock>& freeList,
                             std::vector<DeferredRangeFree>& deferred,
                             uint32_t& usedCount,
                             uint64_t completed);
void reclaimDeferredFreesLocked();
bool allocFromFreeList(std::vector<FreeBlock>& list, uint32_t count,
                       uint32_t& usedCount, uint32_t* outOffset);
bool ensureStagingSlotAllocatedLocked(UINT slot);
bool stageBytesLocked(const void* data, size_t size, uint64_t align,
                      ID3D12Resource*& outRes, uint64_t& outOffset);

bool createRootSignatureLocked(ID3D12Device* dev);
bool createPsosLocked(ID3D12Device* dev);
void shutdownLocked();
void writeBatchDescriptorsLocked(ID3D12Device* dev, UINT slot, UINT batchIdx, UINT base,
                                 ID3D12Resource* instBuf, uint32_t instOffset, uint32_t instCount,
                                 Dx12Object* atlasTex, Dx12Object* lightmapTex);

}  // namespace dx12mc::gpu_items
