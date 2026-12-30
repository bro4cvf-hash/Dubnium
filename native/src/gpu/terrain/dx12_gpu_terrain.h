#pragma once

// GPU-driven D3D12 terrain engine for DirectXmod (MC 26.2).
// Owns persistent mega-arena vertex buffer, shared static quad index buffer,
// 3-slot mapped upload staging ring, section descriptor buffer, reverse-Z MIN
// Hi-Z depth pyramid, compute frustum/Hi-Z/bucket culling, and ExecuteIndirect
// graphics pipelines.

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <cstdint>
#include <string>

namespace dx12mc {
struct CommandContext;
struct CopyBufferRegionOp;
struct Dx12Object;
}  // namespace dx12mc

namespace dx12mc::gpu_terrain {

// ---------------------------------------------------------------------------
// Exact binary contracts (MUST match Java side 100%)
// ---------------------------------------------------------------------------

// 16-byte compact terrain vertex (pos quantized q/1024 - 16, RGBA8, UNORM16 UV).
struct GpuPackedVertex16 {
    uint16_t posX;
    uint16_t posY;
    uint16_t posZ;
    uint16_t light;  // blockLight = light & 0xFF, skyLight = (light >> 8) & 0xFF
    uint32_t color;  // RGBA8_UNORM
    uint16_t uvU;    // UNORM16 [0, 1]
    uint16_t uvV;    // UNORM16 [0, 1]
};
static_assert(sizeof(GpuPackedVertex16) == 16, "GpuPackedVertex16 must be 16 bytes");

// 20-byte terrain vertex (same first 12B + float UV).
struct GpuPackedVertex20 {
    uint16_t posX;
    uint16_t posY;
    uint16_t posZ;
    uint16_t light;
    uint32_t color;
    float uvU;
    float uvV;
};
static_assert(sizeof(GpuPackedVertex20) == 20, "GpuPackedVertex20 must be 20 bytes");

// GpuSectionDesc flags
static constexpr uint32_t kSectionFlagValid          = 1u << 0;
static constexpr uint32_t kSectionFlagHasSolid       = 1u << 1;
static constexpr uint32_t kSectionFlagHasCutout      = 1u << 2;
static constexpr uint32_t kSectionFlagHasTranslucent = 1u << 3;
static constexpr uint32_t kSectionFlagFullCube       = 1u << 4;

// Buckets: 0:+X, 1:-X, 2:+Y, 3:-Y, 4:+Z, 5:-Z, 6:unoriented
static constexpr uint32_t kSectionBucketCount = 7;

struct GpuSectionDesc {
    int32_t secX;
    int32_t secY;
    int32_t secZ;
    uint32_t flags;
    float localMinX;
    float localMinY;
    float localMinZ;
    uint32_t solidBucketMask;
    float localMaxX;
    float localMaxY;
    float localMaxZ;
    uint32_t cutoutBucketMask;
    uint32_t solidBucketVertexStart[kSectionBucketCount];
    uint32_t solidBucketQuadCount[kSectionBucketCount];
    uint32_t cutoutBucketVertexStart[kSectionBucketCount];
    uint32_t cutoutBucketQuadCount[kSectionBucketCount];
    uint32_t translucentVertexStart;
    uint32_t translucentQuadCount;
    uint32_t _tPad0;  // optional chunk fade-in factor float (read via asfloat) when kFrameFlagEnableFadeIn is set
    uint32_t _tPad1;  // reserved / future per-section flags
};
static_assert(sizeof(GpuSectionDesc) == 176, "GpuSectionDesc must be 176 bytes");

// GpuFrameUniforms flags (stored as float bits, read via asuint() in HLSL)
static constexpr uint32_t kFrameFlagHizValid         = 1u << 0;
static constexpr uint32_t kFrameFlagFlipY            = 1u << 1;
static constexpr uint32_t kFrameFlagEnableBucketCull = 1u << 2;
static constexpr uint32_t kFrameFlagEnableHiZ        = 1u << 3;
static constexpr uint32_t kFrameFlagReverseZ         = 1u << 4;
static constexpr uint32_t kFrameFlagEnableRgss       = 1u << 5;
static constexpr uint32_t kFrameFlagEnableFadeIn     = 1u << 6;
static constexpr uint32_t kFrameFlagGraphCull        = 1u << 7;
static constexpr uint32_t kFrameFlagEnableFogCull    = 1u << 8;

struct GpuFrameUniforms {
    float viewProj[16];       // JOML column-major -> HLSL row_major float4x4
    float frustumPlanes[24];  // 6 inward-facing normalized float4 planes (cam-rel)
    int32_t camSecX;
    int32_t camSecY;
    int32_t camSecZ;
    float camFracX;
    float camFracY;
    float camFracZ;
    float nearPlane;
    float farPlane;
    float hizWidth;
    float hizHeight;
    float invHizWidth;
    float invHizHeight;
    uint32_t hizMipCount;
    uint32_t sectionCount;
    uint32_t maxSolidArgs;
    uint32_t maxCutoutArgs;
    float fogR;
    float fogG;
    float fogB;
    float fogA;
    float fogStart;
    float fogEnd;
    float alphaCutoff;
    float flags;
};
static_assert(sizeof(GpuFrameUniforms) == 256, "GpuFrameUniforms must be 256 bytes");

// Indirect command stride (pure DrawIndexed; sectionIdx passed via StartInstanceLocation -> VB slot 1).
struct GpuTerrainDrawCmd {
    D3D12_DRAW_INDEXED_ARGUMENTS draw;
};
static_assert(sizeof(GpuTerrainDrawCmd) == 20, "GpuTerrainDrawCmd must be 20 bytes");

// Render pass indices
static constexpr int kPassSolid       = 0;
static constexpr int kPassCutout      = 1;
static constexpr int kPassTranslucent = 2;

// ---------------------------------------------------------------------------
// Public C++ API (used by both jni_bridge_gpu_terrain.cpp and dx12_bench.cpp)
// ---------------------------------------------------------------------------

// Initialize persistent GPU resources & pipelines.
// maxVertices <= 0 defaults to 8,388,608 (8M vertices).
// maxSections <= 0 defaults to 16,384.
bool init(int maxVertices = 8388608, int maxSections = 16384, bool use20ByteVerts = false);
void shutdown();
bool isReady();

int getMeshShaderTier();
int getRaytracingTier();
bool isMeshShaderActive();
void setMeshShaderEnabled(bool enabled);

// Coalescing free-list sub-allocator with fence-gated deferred frees.
// Returns vertex offset >= 0 on success, -1 on OOM / not ready.
int allocVertices(int vertexCount);
void freeVertices(int vertexOffset, int vertexCount);

// Stage vertex bytes into the upload ring for copy on flushUploads().
bool uploadVertices(const void* data, size_t byteSize, int dstVertexOffset, int vertexCount);

// Stage a 176-byte GpuSectionDesc update or invalidate a section slot.
bool updateSection(int sectionIdx, const GpuSectionDesc& desc);
void removeSection(int sectionIdx);

// Record all queued CopyBufferRegion commands onto ctx->commandList and
// transition destination buffers to their shader/IA read states.
void flushUploads(CommandContext* ctx);

// Write GpuFrameUniforms (256B) to the current frame slot CBV upload buffer.
bool setFrameUniforms(CommandContext* ctx, const GpuFrameUniforms& uniforms);

// Upload per-slot cave-graph visibility bitmask (1 bit per section slot) into the
// current frame slot's persistently mapped UPLOAD buffer (zero barriers).
bool setGraphVisBits(CommandContext* ctx, const uint32_t* words, uint32_t wordCount);

// Build conservative MIN Hi-Z depth pyramid (R32_FLOAT) from depthTex.
// Restores gCtx.drawHeap / gCtx.samplerHeap and invalidates cached cmd state.
void buildHiZ(CommandContext* ctx, Dx12Object* depthTex, int depthWidth, int depthHeight);

// Reset indirect count buffer and run cs_5_1 frustum + Hi-Z + bucket cull.
// Restores gCtx.drawHeap / gCtx.samplerHeap and invalidates cached cmd state.
void dispatchCull(CommandContext* ctx, int maxSectionCount);

// Issue a single ExecuteIndirect for solid (pass=0) or cutout (pass=1).
// Restores gCtx.drawHeap / gCtx.samplerHeap and invalidates cached cmd state.
void renderPass(CommandContext* ctx, int pass,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* samplerObj,
    bool hasDepth, bool flipY, int width, int height);

// Issue solid (pass=0) and cutout (pass=1) draws in one descriptor-heap switch,
// one set of resource transitions/SRV checks, and one restoreDeviceHeaps() call.
void renderSolidAndCutout(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* samplerObj,
    bool hasDepth, bool flipY, int width, int height);

// Two-phase Hi-Z occlusion culling (SM 6.5 AS+MS only).
bool isTwoPhaseHiZSupported();
void renderPhase1Solid(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* samplerObj,
    bool hasDepth, bool flipY, int width, int height);
void renderPhase2SolidAndCutout(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* samplerObj,
    bool hasDepth, bool flipY, int width, int height);

// Issue sorted translucent (pass=2) ExecuteIndirect draws (alpha blended + depth-only write pass so clouds stay behind water).
// Always uses the GPU-sorted indirect path (never AS+MS).
// Restores gCtx.drawHeap / gCtx.samplerHeap and invalidates cached cmd state.
void renderTranslucent(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* samplerObj,
    bool hasDepth, bool flipY, int width, int height);

// Internal helpers for dx12_scene::executeFrameGraph (single bindlessHeap + universal root sig).
void renderOpaqueInScene(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView,
    bool hasDepth, bool flipY, int width, int height);
void renderTranslucentInScene(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView,
    bool hasDepth, bool flipY, int width, int height);

// Render a real depth-only sun shadow map (shadowtex0) from DEFAULT VRAM terrain buffers.
// Reuses vertexArena, sectionBuffer, indexBuffer, sectionIdBuffer, and univRootSig.
// Returns a Dx12Object* (Kind::TextureView, DXGI_FORMAT_R32_FLOAT) handle, or 0 on skip/failure.
int64_t renderShadowMap(CommandContext* ctx, const void* frameCb256,
    Dx12Object* atlasView, int res, int distortMode, float distortBias, float zScale);
int64_t getShadowViewHandle();

// Diagnostics / stats
int getArenaUsedVertices();
int getArenaCapacityVertices();
int getActiveSectionCount();
const std::string& getLastError();

// Read-only view of the current Hi-Z depth pyramid (non-owning texture pointer,
// valid only on the render thread while the terrain engine is alive).
// Outside buildHiZ(), texture is always in D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE.
struct HiZPyramidInfo {
    ID3D12Resource* texture = nullptr;
    int width = 0;
    int height = 0;
    uint32_t mipCount = 0;
    bool reverseZ = true;
    bool valid = false;
};
HiZPyramidInfo getHiZPyramidInfo();

// Read-only view of active DEFAULT terrain buffers for external batched uploaders (e.g. dx12_scene).
struct ActiveTargetInfo {
    ID3D12Resource* vertexArena = nullptr;
    ID3D12Resource* sectionBuffer = nullptr;
    uint64_t vertexArenaBytes = 0;
    uint32_t maxSections = 0;
    uint32_t vertexStride = 0;
    bool ready = false;
    bool meshShaderActive = false;
    bool sharedArena = false;
    bool univRootSig = false;
    bool useBindlessHeap = false;
};
ActiveTargetInfo getActiveTargetInfo();

// Per-section state delta applied alongside flushExternalCopies().
struct ExternalSectionMeta {
    uint32_t sectionSlot = 0;
    uint8_t valid = 0;
    uint8_t hasTranslucent = 0;
};

// Record externally staged CopyBufferRegionOp entries targeting active vertexArena/sectionBuffer
// under gState.mutex with a single barrier pair and consistent state tracking.
void flushExternalCopies(CommandContext* ctx,
    const CopyBufferRegionOp* copyOps, size_t copyCount,
    bool touchVerts, bool touchSecs,
    const ExternalSectionMeta* sectionMeta, size_t sectionMetaCount);

}  // namespace dx12mc::gpu_terrain
