#pragma once

// Unified native D3D12 scene engine for DirectXmod (Phase 3A).
// Owns:
//  - 4-slot dynamic frame ring (32 MB total: persistently mapped UPLOAD; write-once, never read back)
//  - 4-slot static upload slab (64 MB mapped UPLOAD ring for async COPY queue streaming)
//  - Default-heap VRAM terrain vertexArena + GPU section descriptor buffer
//  - 1 global SHADER_VISIBLE CBV/SRV/UAV bindless descriptor heap (16384 slots)
//  - 1 universal root signature (8 root constants, frame CBV, bindless SRV table, UAV table, 3 static samplers)
//  - Fence-gated static terrain streaming (zero holes, zero graphics-queue stall)
//  - Single native frame-graph command-stream executor

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <cstdint>
#include <string>

namespace dx12mc {
struct CommandContext;
struct Dx12Object;
}  // namespace dx12mc

namespace dx12mc::scene {

// ---------------------------------------------------------------------------
// Exact binary ABI contracts (MUST match Java Dx12SceneNative 100%)
// ---------------------------------------------------------------------------

static constexpr uint32_t kSceneFrameSlots = 4;
static constexpr uint32_t kSceneFrameRingSlotBytes = 8u * 1024u * 1024u;   // 8 MB/slot * 4 = 32 MB
static constexpr uint32_t kSceneStaticSlabSlotBytes = 16u * 1024u * 1024u; // 16 MB/slot * 4 = 64 MB

static constexpr uint32_t kSceneFrameRingTotalBytes = kSceneFrameSlots * kSceneFrameRingSlotBytes;
static constexpr uint32_t kSceneStaticSlabTotalBytes = kSceneFrameSlots * kSceneStaticSlabSlotBytes;

// Global bindless CBV/SRV/UAV descriptor heap layout
static constexpr uint32_t kBindlessHeapCapacity = 16384;
static constexpr uint32_t kPerFrameDescCount = 16;
static constexpr uint32_t kBindlessSrvBase = kSceneFrameSlots * kPerFrameDescCount; // 64
static constexpr uint32_t kBindlessSrvCount = kBindlessHeapCapacity - kBindlessSrvBase; // 16320
static constexpr uint32_t kUavTableCount = 8;

// SceneCmd opcodes
static constexpr uint32_t kCmdClear                = 1;
static constexpr uint32_t kCmdTerrainOpaque        = 2;
static constexpr uint32_t kCmdTerrainTranslucent   = 3;
static constexpr uint32_t kCmdInstancesSolid       = 4;
static constexpr uint32_t kCmdInstancesTranslucent = 5;
static constexpr uint32_t kCmdParticlesCompute     = 6;
static constexpr uint32_t kCmdAnimTexCompute       = 7;
static constexpr uint32_t kCmdUiQuadBatch          = 8;
static constexpr uint32_t kCmdBarrierFlush         = 9;

// GpuSceneInstance (96 bytes)
struct GpuSceneInstance {
    float mat[12];
    float color[4];
    float uvRect[4];
    uint32_t meshId;
    uint32_t flags;
    uint32_t light;
    uint32_t texSlot;
};
static_assert(sizeof(GpuSceneInstance) == 96, "GpuSceneInstance must be 96 bytes");

// SceneCmd (32 bytes)
struct SceneCmd {
    uint32_t opcode;
    uint32_t flags;
    uint32_t arg0;
    uint32_t arg1;
    uint32_t arg2;
    uint32_t arg3;
    uint64_t payloadOffset;
};
static_assert(sizeof(SceneCmd) == 32, "SceneCmd must be 32 bytes");

// SceneCopyOp (24 bytes)
struct SceneCopyOp {
    uint64_t srcOffset;
    uint64_t dstOffset;
    uint64_t sizeBytes;
};
static_assert(sizeof(SceneCopyOp) == 24, "SceneCopyOp must be 24 bytes");

// SceneSectionOp (192 bytes)
struct SceneSectionOp {
    uint32_t sectionSlot;
    uint32_t flags;
    uint32_t dstVertStart;
    uint32_t reserved;
    uint8_t desc176[176];
};
static_assert(sizeof(SceneSectionOp) == 192, "SceneSectionOp must be 192 bytes");

// ---------------------------------------------------------------------------
// Public C++ API
// ---------------------------------------------------------------------------

// Initialize unified native scene resources.
// maxVertices <= 0 defaults to 8,388,608 (16B/vert = 128 MB DEFAULT VRAM).
// maxSections <= 0 defaults to 16,384 (176B/sec = ~2.88 MB DEFAULT VRAM).
// maxInstances <= 0 defaults to 65,536.
// preferGpuUpload is retained for ABI compatibility and ignored (always UPLOAD for non-ReBAR GPUs).
bool init(int maxVertices = 8388608, int maxSections = 16384,
          int maxInstances = 65536, bool preferGpuUpload = false);
void shutdown();
bool isReady();
bool isGpuUploadHeap();
bool isAsyncCopyQueueActive();

// Persistently mapped rings (valid between init() and shutdown()).
void* getDynamicRingPtr();
void* getStaticUploadSlabPtr();
uint32_t getDynamicSlotBytes();
uint32_t getStaticSlabSlotBytes();

// Select/validate active frame slot (returns slot in [0, kSceneFrameSlots)).
int beginFrameSlot(int slotHint);

// Enqueue static terrain copies from staticUploadSlab[slabSlot] -> DEFAULT vertexArena.
// Each section's kSectionFlagValid bit is forced OFF in the GPU section buffer until
// the copy fence signals (zero holes / zero stale-geometry flashes).
// Returns the copy fence value (or synthetic fallback marker if copy queue is disabled).
uint64_t submitStaticTerrainCopies(int slabSlot,
                                   int sectionOpCount, const SceneSectionOp* sectionOps,
                                   int copyOpCount, const SceneCopyOp* copyOps);

// Promote pending sections whose copy fence <= completedCopyFenceValue().
// Lock-free fast path when no sections are pending.
// Returns the number of newly activated sections.
int pollCompletedStaticCopies();

// Execute a flat SceneCmd stream from dynamicRing[frameSlot] + cmdOffset.
// Binds the single global bindless descriptor heap + universal root signature once.
// Safe to call before world shaders are attached (e.g. from unit tests / dx12_bench.exe).
bool executeFrameGraph(CommandContext* ctx,
                       int frameSlot,
                       uint64_t cmdOffset,
                       uint64_t cmdCount,
                       Dx12Object* colorTarget,
                       Dx12Object* depthTarget,
                       int width,
                       int height);

// Diagnostics / stats
uint64_t getLastCopyFence();
uint64_t getCompletedCopyFence();
int getValidSectionCount();
int getPendingCopySectionCount();
const std::string& getLastError();

}  // namespace dx12mc::scene
