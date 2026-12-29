#pragma once

// Internal state and shared helpers for dx12_gpu_block_entities TUs.

#include "dx12_gpu_be.h"
#include "dx12_scene.h"
#include "dx12_timed_lock.h"

#include <wrl/client.h>

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace dx12mc::gpu_be {

using Microsoft::WRL::ComPtr;

inline constexpr UINT kFrameSlots = scene::kSceneFrameSlots;  // 4
inline constexpr UINT kStagingSlotBytes = 4u * 1024u * 1024u;  // 4 MB/slot
inline constexpr uint64_t kOverflowPoolMaxBytes = 16ull * 1024u * 1024u;
inline constexpr UINT kDescStridePerSlot = 32u;
static_assert(kFrameSlots * kDescStridePerSlot <= scene::kBindlessBlockEntitiesCount,
              "gpu_be descriptor layout exceeds scene reservation");

// Descriptor offsets inside each frame slot's 32-descriptor slice:
inline constexpr UINT kDescGfxInstances = 0;   // t0, space0 (gfx)
inline constexpr UINT kDescGfxBases     = 1;   // t1, space0 (gfx)
inline constexpr UINT kDescGfxMeshes    = 2;   // t2, space0 (gfx)
inline constexpr UINT kDescGfxSprites   = 3;   // t3, space0 (gfx)
inline constexpr UINT kDescGfxVertArena = 4;   // t4, space0 (gfx)
inline constexpr UINT kDescGfxIdxArena  = 5;   // t5, space0 (gfx)
inline constexpr UINT kDescGfxLightmap  = 6;   // t6, space0 (gfx)
inline constexpr UINT kDescCullSections = 8;   // t0, space0 (cull)
inline constexpr UINT kDescCullHiZ      = 9;   // t1, space0 (cull)
inline constexpr UINT kDescCullArgsUav  = 10;  // u0, space0 (cull)
inline constexpr UINT kDescCullCntUav   = 11;  // u1, space0 (cull)

inline constexpr UINT kMaxFrameCbvSlots = 8u;
inline constexpr UINT kCountBufferBytes = 256u;  // >= kBePassCount * 4, aligned for CBV/UAV

// Index-count bucketing thresholds (prevents 36-index chest parts from padding to 256).
inline constexpr uint32_t kBucketSmall = 36u;
inline constexpr uint32_t kBucketMed0  = 72u;
inline constexpr uint32_t kBucketMed1  = 144u;
inline constexpr uint32_t kBucketMed2  = 256u;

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

struct DrawRangeEntry {
    GpuBeSectionDesc desc{};
};

struct SectionEntry {
    uint64_t sectionKey = 0;
    int gpuOffset = 0;
    int instanceCount = 0;
    int passMode = kBePassOpaque;
    std::vector<DrawRangeEntry> ranges;
};

struct State {
    std::mutex mutex;
    bool ready = false;
    std::atomic<bool> readyAtomic{false};
    bool tier1Mode = false;
    std::string lastError;

    int maxInstances = kDefaultMaxInstances;
    int maxDrawRanges = kMaxDrawRanges;

    // Persistent DEFAULT VRAM buffers
    ComPtr<ID3D12Resource> instanceBuf;
    ComPtr<ID3D12Resource> basisBuf;
    ComPtr<ID3D12Resource> meshBuf;
    ComPtr<ID3D12Resource> spriteBuf;
    ComPtr<ID3D12Resource> sectionBuf;
    ComPtr<ID3D12Resource> indirectArgsBuf;
    ComPtr<ID3D12Resource> countsBuf;

    D3D12_RESOURCE_STATES instanceState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES basisState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES meshState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES spriteState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES sectionState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES indirectArgsState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES countsState = D3D12_RESOURCE_STATE_COMMON;

    // CPU-only UAV heap for ClearUnorderedAccessViewUint on countsBuf
    ComPtr<ID3D12DescriptorHeap> cpuUavHeap;

    // Frame CBV upload rings
    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};
    D3D12_GPU_VIRTUAL_ADDRESS frameUniformGpuVa[kFrameSlots] = {};
    UINT frameUniformCursor[kFrameSlots] = {};
    UINT activeFrameCbvSlot[kFrameSlots] = {};
    GpuBeFrameUniforms lastUniforms{};
    bool hasUniforms = false;

    // Upload staging ring + overflow pool
    ComPtr<ID3D12Resource> stagingRing[kFrameSlots];
    uint8_t* stagingPtr[kFrameSlots] = {};
    uint64_t stagingCursor[kFrameSlots] = {};
    uint64_t slotPendingFence[kFrameSlots] = {};
    std::vector<OverflowBuf> overflow[kFrameSlots];
    std::vector<OverflowBuf> overflowPool;
    uint64_t overflowPoolBytes = 0;
    UINT activeUploadSlot = 0;
    std::vector<PendingCopy> pendingCopies;
    std::atomic<bool> hasPendingCopyFlag{false};

    // Instance free-list allocator
    std::vector<FreeBlock> instFreeList;
    std::vector<DeferredRangeFree> instDeferredFrees;
    int usedInstances = 0;

    // Section registry + flattened GPU section table
    std::unordered_map<uint64_t, SectionEntry> sections;
    std::vector<GpuBeSectionDesc> flatSections;
    uint32_t passDrawCap[kBePassCount] = {};
    bool sectionsDirty = false;
    int basisHighWater = 0;
    int meshHighWater = 0;
    int spriteHighWater = 0;

    // Command list generation tracking & cached descriptor keys
    CommandContext* lastCmdCtx = nullptr;
    uint64_t lastCmdFence = UINT64_MAX;
    UINT lastCmdSlot = UINT_MAX;
    bool staticDescsWritten[kFrameSlots] = {};
    ID3D12Resource* cachedVertArena[kFrameSlots] = {};
    ID3D12Resource* cachedIdxArena[kFrameSlots] = {};
    uint64_t cachedLightmapCpu[kFrameSlots] = {};
    ID3D12Resource* cachedHizRes[kFrameSlots] = {};

    // Prepared compute-cull state for split pre-pass / in-RenderPass draw-only execution
    bool preparedValid = false;
    CommandContext* preparedCtx = nullptr;
    uint64_t preparedFence = UINT64_MAX;
    UINT preparedListSlot = UINT_MAX;
    UINT preparedDescSlot = 0;
    uint32_t preparedPassCaps[kBePassCount] = {};
    uint32_t preparedMaxRanges = 0;
    D3D12_GPU_VIRTUAL_ADDRESS preparedCbvAddr = 0;
    int preparedRevZ = 0;

    // Pipelines & command signature (reuses scene universal root sig)
    ComPtr<ID3D12CommandSignature> cmdSig;
    ComPtr<ID3D12PipelineState> cullPso;
    ComPtr<ID3D12PipelineState> bePso[kBePassCount][2][2];
};

extern State gState;

void setErr(const std::string& msg);
uint64_t alignUp(uint64_t v, uint64_t a);
void normalizeVec3(float v[3]);
ComPtr<ID3D12Resource> createBufferRes(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initState,
    const char* name);
ComPtr<ID3DBlob> compileShader(const char* src, const char* entry, const char* target,
    const char* label, const D3D_SHADER_MACRO* defines = nullptr);

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT slot, UINT offset);
D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT slot, UINT offset);
void syncCommandListGeneration(CommandContext* ctx);
void markSlotUsed(UINT slot);
void queueBarrier(D3D12_RESOURCE_BARRIER* arr, UINT& count, ID3D12Resource* res,
    D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst);

void recycleStagingSlotIfDoneLocked(UINT slot);
bool ensureStagingSlotAllocatedLocked(UINT slot);
bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset);
void flushCopiesLocked(CommandContext* ctx);

void coalesceFreeList(std::vector<FreeBlock>& list);
void reclaimInstFreesLocked();
int allocFromFreeList(std::vector<FreeBlock>& list, int count, int& usedCount);

bool createPipelines(ID3D12Device* dev);
void clearSectionsLocked();

}  // namespace dx12mc::gpu_be
