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

// Bindless SRV sub-range reservations inside [64..16383] for Waves A-C.
static constexpr uint32_t kBindlessEntitiesBase  = 64;
static constexpr uint32_t kBindlessEntitiesCount = 4096;
static constexpr uint32_t kBindlessAnimTexBase   = 4160;
static constexpr uint32_t kBindlessAnimTexCount  = 1024;
static constexpr uint32_t kBindlessUiTexBase     = 5184;
static constexpr uint32_t kBindlessUiTexCount    = 512;
static constexpr uint32_t kBindlessTerrainBase        = 5696;
static constexpr uint32_t kBindlessTerrainCount       = 640;  // 4 frame slots * 160 descriptors
static constexpr uint32_t kBindlessEntitiesFrameBase  = 6336;
static constexpr uint32_t kBindlessEntitiesFrameCount = 512;  // 4 frame slots * 16 passes * 8 descriptors
static constexpr uint32_t kBindlessItemsBase          = 6848;
static constexpr uint32_t kBindlessItemsCount         = 1024; // 4 frame slots * 32 batches * 8 descriptors
static constexpr uint32_t kBindlessParticlesBase      = 7872;
static constexpr uint32_t kBindlessParticlesCount     = 256;  // 4 frame slots * 16 batches * 4 descriptors
static constexpr uint32_t kBindlessWeatherBase        = 8128;
static constexpr uint32_t kBindlessWeatherCount       = 256;  // 4 frame slots * 16 batches * 4 descriptors
static constexpr uint32_t kBindlessUiFrameBase        = 8384;
static constexpr uint32_t kBindlessUiFrameCount       = 320;  // 4*26*3=312 glyph + 4 ui = 316
static constexpr uint32_t kBindlessAnimTexFrameBase   = 8704;
static constexpr uint32_t kBindlessAnimTexFrameCount  = 128;  // 4 frame slots * 16 dispatches * 2 descriptors
static constexpr uint32_t kBindlessParticlesCullBase  = 8832;
static constexpr uint32_t kBindlessParticlesCullCount = 256;  // 4 frame slots * 16 cull batches * 4 descriptors
static constexpr uint32_t kBindlessBlockEntitiesBase  = 9088;
static constexpr uint32_t kBindlessBlockEntitiesCount = 128;  // 4 frame slots * 32 descriptors
static constexpr uint32_t kBindlessFreeBase           = 9216; // 7,168 free slots left in 16,384 heap
static_assert(kBindlessEntitiesBase + kBindlessEntitiesCount <= kBindlessAnimTexBase, "Entities bindless overflow");
static_assert(kBindlessAnimTexBase + kBindlessAnimTexCount <= kBindlessUiTexBase, "AnimTex bindless overflow");
static_assert(kBindlessUiTexBase + kBindlessUiTexCount <= kBindlessTerrainBase, "UI tex bindless overflow");
static_assert(kBindlessTerrainBase + kBindlessTerrainCount <= kBindlessEntitiesFrameBase, "Terrain desc overflow");
static_assert(kBindlessEntitiesFrameBase + kBindlessEntitiesFrameCount <= kBindlessItemsBase, "Entities frame desc overflow");
static_assert(kBindlessItemsBase + kBindlessItemsCount <= kBindlessParticlesBase, "Items desc overflow");
static_assert(kBindlessParticlesBase + kBindlessParticlesCount <= kBindlessWeatherBase, "Particles desc overflow");
static_assert(kBindlessWeatherBase + kBindlessWeatherCount <= kBindlessUiFrameBase, "Weather desc overflow");
static_assert(kBindlessUiFrameBase + kBindlessUiFrameCount <= kBindlessAnimTexFrameBase, "UI frame desc overflow");
static_assert(kBindlessAnimTexFrameBase + kBindlessAnimTexFrameCount <= kBindlessParticlesCullBase, "AnimTex frame desc overflow");
static_assert(kBindlessParticlesCullBase + kBindlessParticlesCullCount <= kBindlessBlockEntitiesBase, "Particles cull desc overflow");
static_assert(kBindlessBlockEntitiesBase + kBindlessBlockEntitiesCount <= kBindlessFreeBase, "Block entities desc overflow");
static_assert(kBindlessFreeBase <= kBindlessHeapCapacity, "Bindless sub-ranges overflow heap");

// SceneCmd opcodes
// For kCmdTerrainOpaque / kCmdTerrainTranslucent:
//   flags: bit0=hasDepth, bit1=flipY, bit2=dispatchHiZ (opaque), bit3=dispatchCull (opaque)
//   arg0:  maxSectionCount override for dispatchCull (0 = scene maxSections)
//   arg1:  reserved (0)
//   arg2/arg3: low32/high32 pointer to atlas Dx12Object* (0 = skip draw, keep root consts)
//   payloadOffset: pointer to lightmap Dx12Object* (0 = skip draw, keep root consts)
// For kCmdInstancesSolid / kCmdInstancesTranslucent:
//   flags: bit0=hasDepth, bit1=flipY, bit2=targetItems (0=gpu_entities, 1=gpu_items)
//   arg0:  instanceCount (0 = skip draw, keep root consts)
//   arg1:  passMode (entities: kPassOpaque..kPassDecal; items: kPassOpaque..kPassGlint)
//   arg2/arg3: low32/high32 pointer to lightmap Dx12Object* (0 = white fallback)
//   payloadOffset: byte offset in dynamicRing[frameSlot] of packed instance records
// For kCmdParticlesCompute:
//   flags: bit0=hasDepth, bit1=flipY, bit2=translucent
//   arg0:  instanceCount (0 = safe no-op, keep root consts)
//   arg1:  reserved (0)
//   arg2/arg3: low32/high32 pointer to atlas Dx12Object* (0 = white fallback)
//   payloadOffset: byte offset in dynamicRing[frameSlot] of packed GpuParticleInstance records
// For kCmdWeatherBatch:
//   flags: bit0=hasDepth, bit1=flipY
//   arg0:  columnCount (0 = safe no-op, keep root consts)
//   arg1:  reserved (0)
//   arg2/arg3: low32/high32 pointer to weather Dx12Object* (0 = white fallback)
//   payloadOffset: byte offset in dynamicRing[frameSlot] of packed GpuWeatherColumn records
static constexpr uint32_t kCmdClear                = 1;
static constexpr uint32_t kCmdTerrainOpaque        = 2;
static constexpr uint32_t kCmdTerrainTranslucent   = 3;
static constexpr uint32_t kCmdInstancesSolid       = 4;
static constexpr uint32_t kCmdInstancesTranslucent = 5;
static constexpr uint32_t kCmdParticlesCompute     = 6;
static constexpr uint32_t kCmdAnimTexCompute       = 7;
static constexpr uint32_t kCmdUiQuadBatch          = 8;
static constexpr uint32_t kCmdBarrierFlush         = 9;
static constexpr uint32_t kCmdWeatherBatch         = 10;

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

// Lazily initialize ONLY the shared universal root signature, global bindless heap,
// and 1x1 white fallback texture (zero arena/slab VRAM). Safe to call from title-screen
// engines (ui-text, anim-tex) before full scene::init() runs with Java config.
bool ensureSharedCore();
bool isSharedCoreReady();

// Initialize unified native scene resources.
// maxVertices <= 0 defaults to 8,388,608 (16B/vert = 128 MB, 20B/vert = 160 MB DEFAULT VRAM).
// maxSections <= 0 defaults to 16,384 (176B/sec = ~2.88 MB DEFAULT VRAM).
// maxInstances <= 0 defaults to 65,536.
// Always uses non-ReBAR UPLOAD + DEFAULT VRAM (never D3D12_HEAP_TYPE_GPU_UPLOAD).
bool init(int maxVertices = 8388608, int maxSections = 16384,
          int maxInstances = 65536, bool use20ByteVerts = false);
void shutdown();
bool isReady();
bool isGpuUploadHeap();
bool isAsyncCopyQueueActive();
uint32_t getVertexStrideBytes();

// Persistently mapped rings (valid between init() and shutdown()).
void* getDynamicRingPtr();
void* getStaticUploadSlabPtr();
uint32_t getDynamicSlotBytes();
uint32_t getStaticSlabSlotBytes();

// Shared resource getters (valid between init() and shutdown(); non-owning raw pointers).
ID3D12Resource* getVertexArena();
ID3D12Resource* getSectionBuffer();
ID3D12Resource* getSectionStaging();
uint64_t getVertexArenaBytes();
uint32_t getMaxSections();
ID3D12Resource* getStaticUploadSlab();
ID3D12DescriptorHeap* getBindlessHeap();
ID3D12RootSignature* getUniversalRootSignature();
ID3D12Resource* getWhiteTex();
uint32_t getSrvDescSize();
D3D12_CPU_DESCRIPTOR_HANDLE getBindlessHeapStartCpu();
D3D12_GPU_DESCRIPTOR_HANDLE getBindlessHeapStartGpu();

// Upload the shared 1x1 white RGBA8 fallback texture if not yet uploaded on a command list.
void ensureWhiteTexUploaded(ID3D12GraphicsCommandList* list);

// Select/validate active frame slot (returns slot in [0, kSceneFrameSlots)).
int beginFrameSlot(int slotHint);

// Enqueue static terrain copies from staticUploadSlab[slabSlot] -> DEFAULT vertexArena.
// Each section's kSectionFlagValid bit is forced OFF in the GPU section buffer until
// the copy fence signals (zero holes / zero stale-geometry flashes).
// Returns the copy fence value (or synthetic fallback marker if copy queue is disabled).
uint64_t submitStaticTerrainCopies(int slabSlot,
                                   int sectionOpCount, const SceneSectionOp* sectionOps,
                                   int copyOpCount, const SceneCopyOp* copyOps);

// Submit batched static terrain copies from staticUploadSlab[slabSlot] directly into
// dx12_gpu_terrain's active DEFAULT vertexArena + sectionBuffer (targetMode = 1).
// When DX12_COPY_QUEUE=0 (default): records inline CopyBufferRegion with 1 batched barrier pair
// on ctx->commandList and returns 0 (all sections immediately valid, zero holes).
// When DX12_COPY_QUEUE=1: uses submitCopyQueueBatch and keeps kSectionFlagValid OFF until
// pollCompletedStaticCopies() + flushPendingStaticCopies(ctx) promote the sections.
uint64_t submitStaticTerrainCopiesToActiveTerrain(CommandContext* ctx,
                                                  int slabSlot,
                                                  int sectionOpCount,
                                                  const SceneSectionOp* sectionOps,
                                                  int copyOpCount,
                                                  const SceneCopyOp* copyOps);

// Poll completed async COPY queue fences and flush any promoted external section descriptors
// onto ctx->commandList targeting dx12_gpu_terrain's active sectionBuffer.
void flushPendingStaticCopies(CommandContext* ctx);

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

// Frame-graph prologue & phase helpers (folded from dx12_frame_graph).
struct FramePrologueParams {
    Dx12Object* depthTex = nullptr;   // nullable; non-null + depthW/H > 0 runs buildHiZ
    int depthW = 0;
    int depthH = 0;
    int maxSectionCount = 0;          // > 0 runs gpu_terrain::dispatchCull
    bool flushTerrainUploads = false;
    bool flushEntityUploads = false;
    bool flushItemUploads = false;
};

// Must be called OUTSIDE any render pass.
// Binds gCtx.drawHeap once, flushes requested staging uploads, optionally builds
// Hi-Z pyramid and dispatches terrain compute culling.
bool runPrologue(CommandContext* ctx, const FramePrologueParams& params);

// Calls ensureDrawHeapBound(ctx) + gpu_terrain::renderSolidAndCutout(...).
bool renderTerrainOpaquePhase(CommandContext* ctx, Dx12Object* atlasView,
                              Dx12Object* lightmapView, Dx12Object* samplerObj,
                              bool hasDepth, bool flipY, int width, int height);

// Calls ensureDrawHeapBound(ctx) + gpu_terrain::renderTranslucent(...).
bool renderTerrainTranslucentPhase(CommandContext* ctx, Dx12Object* atlasView,
                                   Dx12Object* lightmapView, Dx12Object* samplerObj,
                                   bool hasDepth, bool flipY, int width, int height);

// Read diagnostic counters. Any output pointer may be null.
void getFrameGraphStats(uint64_t* outPrologueCalls, uint64_t* outOpaqueCalls,
                        uint64_t* outTranslucentCalls);

// Diagnostics / stats
uint64_t getLastCopyFence();
uint64_t getCompletedCopyFence();
int getValidSectionCount();
int getPendingCopySectionCount();
const std::string& getLastError();

}  // namespace dx12mc::scene
