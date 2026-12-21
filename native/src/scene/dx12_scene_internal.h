#pragma once

#include "dx12_scene.h"
#include "dx12_gpu_terrain.h"

#include <d3d12.h>
#include <wrl/client.h>

#include <atomic>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

namespace dx12mc::scene {

using Microsoft::WRL::ComPtr;

static constexpr uint32_t kDefaultMaxVertices = 8u * 1024u * 1024u;
static constexpr uint32_t kDefaultMaxSections = 16384u;
static constexpr uint32_t kDefaultMaxInstances = 65536u;
static constexpr uint32_t kMaxBatchedBarriers = 64u;
static constexpr uint32_t kSectionDescBytes = 176u;
static constexpr uint32_t kSectionDescFlagsOffset = 12u; // offsetof(GpuSectionDesc, flags)
static constexpr uint32_t kSectionDescTransQuadsOffset = 164u; // offsetof(GpuSectionDesc, translucentQuadCount)

static_assert(sizeof(gpu_terrain::GpuSectionDesc) == kSectionDescBytes,
              "GpuSectionDesc must remain 176 bytes");

struct PendingSectionEntry {
    uint64_t copyFence = 0;
    uint32_t sectionSlot = 0;
    uint8_t targetMode = 0; // 0 = internal gScene, 1 = external dx12_gpu_terrain
    uint8_t desc176[kSectionDescBytes] = {};
};

struct PendingInlineCopy {
    uint64_t syntheticFence = 0;
    uint64_t srcOffset = 0;
    uint64_t dstOffset = 0;
    uint64_t sizeBytes = 0;
};

struct SceneState {
    std::atomic<bool> sharedCoreInitialized{false};
    bool initialized = false;
    bool asyncCopyQueueActive = false;
    bool use20ByteVerts = false;
    uint32_t vertexStrideBytes = 16u;

    uint32_t maxVertices = 0;
    uint32_t maxSections = 0;
    uint32_t maxInstances = 0;
    uint64_t vertexArenaBytes = 0;
    uint64_t sectionBufferBytes = 0;

    // 4-slot dynamic frame ring (32 MB total: persistently mapped UPLOAD).
    // WARNING: Write-combined memory — strictly write-once-read-once for tiny uniforms,
    // root constants, command stream, and small dirty-delta lists. NEVER read back!
    ComPtr<ID3D12Resource> dynamicRing;
    uint8_t* dynamicRingPtr = nullptr;

    // 4-slot static upload slab (64 MB UPLOAD ring for async COPY streaming)
    ComPtr<ID3D12Resource> staticUploadSlab;
    uint8_t* staticUploadSlabPtr = nullptr;

    // Static terrain VRAM (STRICTLY D3D12_HEAP_TYPE_DEFAULT)
    ComPtr<ID3D12Resource> vertexArena;
    D3D12_RESOURCE_STATES vertexArenaState = D3D12_RESOURCE_STATE_COMMON;

    // GPU section descriptor table (UPLOAD staging mirror + DEFAULT GPU buffer)
    ComPtr<ID3D12Resource> sectionStaging;
    uint8_t* sectionStagingPtr = nullptr;
    ComPtr<ID3D12Resource> sectionBuffer;
    D3D12_RESOURCE_STATES sectionBufferState = D3D12_RESOURCE_STATE_COMMON;

    // 1 global bindless SHADER_VISIBLE CBV/SRV/UAV descriptor heap
    ComPtr<ID3D12DescriptorHeap> bindlessHeap;
    UINT bindlessInc = 0;
    D3D12_CPU_DESCRIPTOR_HANDLE bindlessCpuStart{};
    D3D12_GPU_DESCRIPTOR_HANDLE bindlessGpuStart{};

    // 1 universal root signature
    ComPtr<ID3D12RootSignature> rootSignature;
    uint32_t srvTableCount = kBindlessSrvCount;

    // Shared 1x1 white RGBA8 fallback texture (DEFAULT VRAM + tiny 256B staging buffer)
    ComPtr<ID3D12Resource> whiteTex;
    ComPtr<ID3D12Resource> whiteTexStaging;
    std::atomic<bool> whiteTexUploaded{false};

    // Streaming synchronization state
    std::mutex pendingMutex;
    std::deque<PendingSectionEntry> pendingSections;
    std::vector<PendingInlineCopy> pendingInlineCopies;
    std::vector<uint32_t> dirtySectionSlots;
    std::vector<uint32_t> extDirtySectionSlots;
    std::vector<uint8_t> sectionValidFlags;

    // Reusable scratch vectors for external-target batched terrain uploads
    std::vector<CopyBufferRegionOp> extCopyScratch;
    std::vector<gpu_terrain::ExternalSectionMeta> extMetaScratch;

    std::atomic<uint32_t> pendingSectionCount{0};
    std::atomic<bool> hasPendingFrameWork{false};
    std::atomic<int32_t> validSectionCount{0};
    std::atomic<uint64_t> lastCopyFence{0};
    std::atomic<uint64_t> syntheticCopyFenceSeq{1};
    std::atomic<uint64_t> completedSyntheticCopyFence{0};

    // Frame slot cursor
    std::atomic<int> currentFrameSlot{0};

    // Reusable barrier batching vector for executeFrameGraph
    std::vector<D3D12_RESOURCE_BARRIER> barrierBatch;

    std::string lastError;
};

extern SceneState gScene;
extern std::mutex gSharedCoreMutex;

// dx12_scene_core.cpp
void setError(const std::string& msg);
bool createCommittedBuffer(ID3D12Device* dev,
                           D3D12_HEAP_TYPE heapType,
                           UINT64 sizeBytes,
                           D3D12_RESOURCE_STATES initialState,
                           D3D12_RESOURCE_FLAGS flags,
                           ComPtr<ID3D12Resource>& outRes,
                           HRESULT* outHr = nullptr);
bool createGlobalBindlessHeap(ID3D12Device* dev);
bool createUniversalRootSignature(ID3D12Device* dev, int resourceBindingTier);

// dx12_scene_shared_core.cpp
bool ensureSharedCoreLocked(ID3D12Device* dev, int resourceBindingTier);

// dx12_scene_copies.cpp
void writeSectionDescToStagingLocked(uint32_t slot, const uint8_t* desc176, bool forceInvalid,
                                     bool isExternal = false);
void flushBatchedBarriers(ID3D12GraphicsCommandList* list,
                          std::vector<D3D12_RESOURCE_BARRIER>& barriers);
void queueTransition(ID3D12GraphicsCommandList* list,
                     std::vector<D3D12_RESOURCE_BARRIER>& barriers,
                     ID3D12Resource* res,
                     D3D12_RESOURCE_STATES& currentState,
                     D3D12_RESOURCE_STATES nextState);
void flushPendingInlineCopiesLocked(ID3D12GraphicsCommandList* list);
void flushDirtySectionCopiesLocked(ID3D12GraphicsCommandList* list);
void coalesceContiguousCopies(std::vector<CopyBufferRegionOp>& ops, size_t startIdx);
int pollCompletedStaticCopiesLocked();

// dx12_scene_commands.cpp
bool dispatchSceneCommand(CommandContext* ctx,
                          ID3D12GraphicsCommandList* list,
                          const uint8_t* slotPtr,
                          const SceneCmd& cmd,
                          Dx12Object* colorTarget,
                          Dx12Object* depthTarget,
                          int width,
                          int height,
                          bool& passOpen,
                          std::string& passErr);

}  // namespace dx12mc::scene
