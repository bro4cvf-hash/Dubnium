#pragma once

// Internal state and shared helpers for dx12_gpu_entities TUs.

#include "dx12_gpu_entities.h"
#include "dx12_pending_ranges.h"
#include "dx12_scene.h"
#include "dx12_timed_lock.h"

#include <wrl/client.h>

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace dx12mc::gpu_entities {

using Microsoft::WRL::ComPtr;

// ---------------------------------------------------------------------------
// Constants & Descriptor Heap Layout
// ---------------------------------------------------------------------------
inline constexpr UINT kFrameSlots = 4;
inline constexpr UINT kStagingSlotBytes = 8 * 1024 * 1024;  // 8 MB per upload ring slot
inline constexpr uint64_t kOverflowPoolMaxBytes = 32ull * 1024 * 1024;  // 32 MB pooled overflow cap
inline constexpr UINT kBindlessSkinCount = kMaxBindlessSkins;  // 4096 [0..4095]
inline constexpr UINT kTier1SkinSlots = 128u;  // D3D12 Tier 1 max SRVs per table (space1)
inline constexpr UINT kMaxFramePasses = 16;  // disjoint descriptor blocks per frame slot
inline constexpr UINT kStaticPassIdx = kMaxFramePasses - 1;  // reserved exclusively for staticInstanceBuf SRV
inline constexpr UINT kMaxFrameCbvSlots = 32;  // disjoint 256B FrameCB blocks per frame slot (Root CBV, not drawHeap)
inline constexpr UINT kFrameDescStride = 8;  // per pass block: t0..t5 + headroom
inline constexpr UINT kFrameDescCount = kFrameSlots * kMaxFramePasses * kFrameDescStride;  // 512
inline constexpr UINT kTotalDescCount = kBindlessSkinCount + kFrameDescCount;  // 4608
static_assert(kBindlessSkinCount <= scene::kBindlessEntitiesCount, "gpu_entities skins exceed scene bindless reservation");
static_assert(kFrameDescCount <= scene::kBindlessEntitiesFrameCount, "gpu_entities frame descs exceed scene reservation");

// Offsets inside each frame pass's descriptor block:
inline constexpr UINT kDescPartInstances = 0;  // t0, space0 (VS)
inline constexpr UINT kDescLightmap      = 1;  // t1, space0 (PS)
inline constexpr UINT kDescShadowInsts   = 2;  // t2, space0 (VS)
inline constexpr UINT kDescShadowTex     = 3;  // t3, space0 (PS)
inline constexpr UINT kDescVertexArena   = 4;  // t4, space0 (VS vertex-pulling SRV)
inline constexpr UINT kDescIndexArena    = 5;  // t5, space0 (VS vertex-pulling SRV)

// Combined read states so vertex-pulling (SRV) and ExecuteIndirect (IA) share zero barriers.
inline constexpr D3D12_RESOURCE_STATES kVertexArenaReadState =
    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE |
    D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER;
inline constexpr D3D12_RESOURCE_STATES kIndexArenaReadState =
    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE |
    D3D12_RESOURCE_STATE_INDEX_BUFFER;

inline constexpr int kPassCount = 6;
inline constexpr uint32_t kShadowQuadIndexCount = 6;
inline constexpr uint32_t kPullCubeIndices      = 36;
inline constexpr uint32_t kPullMed0Indices      = 64;
inline constexpr uint32_t kPullMed1Indices      = 128;
inline constexpr uint32_t kPullMaxIndices       = 256;

// ---------------------------------------------------------------------------
// Internal Types & State
// ---------------------------------------------------------------------------

struct FreeBlock {
    int offset = 0;
    int count = 0;
};

struct DeferredRangeFree {
    int offset = 0;
    int count = 0;
    uint64_t fenceValue = 0;
};

struct PendingCopy {
    ID3D12Resource* src = nullptr;
    uint64_t srcOffset = 0;
    ID3D12Resource* dst = nullptr;
    uint64_t dstOffset = 0;
    uint64_t size = 0;
};

struct OverflowBuf {
    ComPtr<ID3D12Resource> res;
    uint64_t size = 0;
    void* mapped = nullptr;
};

struct SkinSlot {
    bool inUse = false;
    int refCount = 0;
    Dx12Object* view = nullptr;
    Dx12Object* sourceTex = nullptr;
    ComPtr<ID3D12Resource> retainedResource;
};

struct DeferredSkinFree {
    int slot = -1;
    uint64_t fenceValue = 0;
};

struct StaticSection {
    uint64_t sectionKey = 0;
    float ox = 0.0f, oy = 0.0f, oz = 0.0f;
    int passMode = kPassOpaque;
    int gpuOffset = 0;
    int count = 0;
    uint32_t maxIdxCount = 0;
};

struct State {
    std::mutex mutex;
    bool ready = false;
    std::string lastError;

    int maxArenaVertices = kDefaultMaxArenaVertices;
    int maxArenaIndices  = kDefaultMaxArenaIndices;
    int maxInstances     = kDefaultMaxInstances;
    int maxShadows       = kDefaultMaxShadows;

    // Geometry arena allocators
    std::vector<FreeBlock> vertFreeList;
    std::vector<DeferredRangeFree> vertDeferredFrees;
    int usedVertices = 0;

    std::vector<FreeBlock> idxFreeList;
    std::vector<DeferredRangeFree> idxDeferredFrees;
    int usedIndices = 0;

    // Persistent GPU geometry arena
    ComPtr<ID3D12Resource> vertexArena;
    ComPtr<ID3D12Resource> indexArena;
    D3D12_GPU_VIRTUAL_ADDRESS vertexArenaGpuVa = 0;
    D3D12_GPU_VIRTUAL_ADDRESS indexArenaGpuVa = 0;

    // Static bootstrap assets (uploaded once on first command list)
    ComPtr<ID3D12Resource> whiteTex;
    ComPtr<ID3D12Resource> whiteTexStaging;
    UINT whiteTexRowPitch = 256;
    bool whiteTexInitPending = true;

    ComPtr<ID3D12Resource> shadowIndexBuf;
    ComPtr<ID3D12Resource> shadowIndexStaging;
    bool shadowIndexInitPending = true;

    // 3-slot mapped UPLOAD staging ring for mesh uploads
    ComPtr<ID3D12Resource> stagingRing[kFrameSlots];
    uint8_t* stagingPtr[kFrameSlots] = {};
    uint64_t stagingCursor[kFrameSlots] = {};
    uint64_t slotPendingFence[kFrameSlots] = {};
    std::vector<OverflowBuf> overflow[kFrameSlots];
    std::vector<OverflowBuf> overflowPool;
    uint64_t overflowPoolBytes = 0;
    UINT activeUploadSlot = 0;
    std::vector<PendingCopy> pendingCopies;

    // 3-slot mapped UPLOAD rings for instances, shadows, indirect args, frame CBV
    // Per-slot bump cursors prevent multi-pass draws within the same command list from
    // overwriting earlier in-flight passes.
    ComPtr<ID3D12Resource> partInstanceRing[kFrameSlots];
    GpuEntityPartInstance* partInstancePtr[kFrameSlots] = {};
    int partInstanceCursor[kFrameSlots] = {};

    ComPtr<ID3D12Resource> shadowInstanceRing[kFrameSlots];
    GpuShadowInstance* shadowInstancePtr[kFrameSlots] = {};
    int shadowInstanceCursor[kFrameSlots] = {};

    ComPtr<ID3D12Resource> indirectArgRing[kFrameSlots];
    GpuEntityDrawCmd* indirectArgPtr[kFrameSlots] = {};
    int indirectArgCursor[kFrameSlots] = {};

    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};
    D3D12_GPU_VIRTUAL_ADDRESS frameUniformGpuVa[kFrameSlots] = {};
    UINT frameUniformCursor[kFrameSlots] = {};
    UINT activeFrameCbvSlot[kFrameSlots] = {};
    uint32_t lastFrameFlags = 0;

    // Reusable CPU scratch buffer for partitioning mixed batches outside write-combined UPLOAD memory
    std::vector<GpuEntityPartInstance> scratchInstances;

    // Tracked internal resource states (reset on new command list generation)
    CommandContext* lastCmdCtx = nullptr;
    uint64_t lastCmdFence = UINT64_MAX;
    UINT lastCmdSlot = UINT_MAX;
    UINT frameDescCursor[kFrameSlots] = {};
    D3D12_RESOURCE_STATES vertexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES indexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES whiteTexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES shadowIdxState = D3D12_RESOURCE_STATE_COMMON;

    // Shared drawHeap slice (4096 bindless skins + per-slot/pass frame blocks)
    D3D12_SHADER_RESOURCE_VIEW_DESC whiteSrvDesc{};
    // 0 = uninitialized, 1 = white fallback SRV, otherwise source cpuHandle.ptr.
    uint64_t cachedLightmapCpu[kFrameSlots][kMaxFramePasses] = {};
    uint64_t cachedShadowTexCpu[kFrameSlots][kMaxFramePasses] = {};
    PendingRanges pendingUploadRanges[kFrameSlots];

    // Bindless skin table tracking
    std::vector<SkinSlot> skins;
    std::vector<int> skinFreeList;
    std::vector<DeferredSkinFree> deferredSkinFrees;
    std::unordered_map<Dx12Object*, int> viewToSkinSlot;
    std::vector<int> pendingSkinTransitions;
    int activeSkinCount = 0;

    // Persistent DEFAULT VRAM arena for static closed block entities (chests/shulkers)
    ComPtr<ID3D12Resource> staticInstanceBuf;
    D3D12_RESOURCE_STATES staticInstanceState = D3D12_RESOURCE_STATE_COMMON;
    std::vector<FreeBlock> staticFreeList;
    std::vector<DeferredRangeFree> staticDeferredFrees;
    int staticUsedInstances = 0;
    int maxStaticInstances = 262144;
    std::unordered_map<uint64_t, StaticSection> staticSections;
    std::atomic<uint32_t> staticSectionCount{0};
    ID3D12Resource* cachedStaticSrvBuf[kFrameSlots] = {};

    // Root signature, CommandSignature & PSOs
    std::atomic<bool> tier1Mode{false};
    UINT maxSkinSlots = kBindlessSkinCount;  // 4096 on Tier 2+, 128 on Tier 1
    bool useUnivRootSig = false;
    bool useBindlessHeap = false;
    bool useSharedWhiteTex = false;
    ComPtr<ID3D12RootSignature> rootSig;
    ComPtr<ID3D12CommandSignature> cmdSig;
    // [pass: 0=opaque, 1=noCull, 2=translucent, 3=glintAdditive, 4=decal, 5=cutoutCull][hasDepth: 0/1][reverseZ: 0/1]
    ComPtr<ID3D12PipelineState> entityPso[kPassCount][2][2];
    ComPtr<ID3D12PipelineState> entityPullPso[kPassCount][2][2];
    // [hasDepth: 0/1][reverseZ: 0/1]
    ComPtr<ID3D12PipelineState> shadowPso[2][2];
};

extern State gState;

void setErr(const std::string& msg);
uint64_t alignUp(uint64_t v, uint64_t a);
ComPtr<ID3D12Resource> createBufferRes(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initState,
    const char* name);
ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label, const D3D_SHADER_MACRO* defines = nullptr);
void syncCommandListGeneration(CommandContext* ctx);
void transitionRes(ID3D12GraphicsCommandList* list, ID3D12Resource* res,
    D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst);
D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT index);
D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT index);
bool ensureEntitiesHeapBound(CommandContext* ctx);
UINT frameDescBase(UINT slot, UINT passIdx);
void normalizeVec3(float v[3]);
void markSlotUsed(UINT slot);

void coalesceFreeList(std::vector<FreeBlock>& list);
void reclaimRangeFreesLocked(std::vector<FreeBlock>& freeList,
                             std::vector<DeferredRangeFree>& deferred,
                             int& usedCount,
                             uint64_t completed);
void reclaimDeferredFreesLocked();
int allocFromFreeList(std::vector<FreeBlock>& list, int count, int& usedCount);

void recycleStagingSlotIfDone(UINT slot);
bool ensureStagingSlotAllocatedLocked(UINT slot);
bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset);
void ensureBootstrapUploadsLocked(CommandContext* ctx);
void writeFrameBufferSrvsLocked(ID3D12Device* dev, UINT slot, UINT passIdx);

void appendPendingSkinTransitionsLocked(CommandContext* ctx,
    D3D12_RESOURCE_BARRIER* barriers, UINT& bCount, UINT maxBarriers);

void shutdownStaticSectionsLocked();

bool createEntityRootSignatureLocked(ID3D12Device* dev);
bool createRootSigAndPipelines(ID3D12Device* dev);
bool renderPartsTier1IfNeeded(CommandContext* ctx, int passMode,
    const GpuEntityPartInstance* instances, int instanceCount,
    Dx12Object* lightmapView, bool hasDepth, int width, int height);
void renderPartsWindow(CommandContext* ctx, int passMode,
    const GpuEntityPartInstance* instances, int instanceCount,
    Dx12Object* lightmapView, bool hasDepth, int width, int height,
    UINT skinWindowBase);

}  // namespace dx12mc::gpu_entities
