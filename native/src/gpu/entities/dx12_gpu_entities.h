#pragma once

// GPU-driven, instanced, bindless D3D12 entity & shadow engine for DirectXmod (MC 26.2).
// Owns:
//   - Persistent ModelPart geometry arena (DEFAULT heap VB + R32_UINT IB) with
//     coalescing free-list sub-allocators and fence-gated deferred frees
//   - 3-slot mapped UPLOAD staging ring for mesh uploads
//   - 3-slot mapped UPLOAD instance rings (parts + shadows) & indirect arg ring
//   - 4,096-slot bindless TEXTURE2D-only skin descriptor table (SM 5.1 space1)
//     pre-filled with a 1x1 white fallback SRV + per-slot/pass frame SRV blocks
//   - Single ExecuteIndirect pass for all entity parts (24B root constant + DrawIndexed)
//   - Single DrawIndexedInstanced pass for all entity drop shadows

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

namespace dx12mc::gpu_entities {

// ---------------------------------------------------------------------------
// Exact binary contracts (MUST match Java Worker 10 100%)
// ---------------------------------------------------------------------------

// 32-byte local ModelPart vertex.
struct GpuEntityVertex {
    float px, py, pz;              // 12B - local ModelPart space in blocks
    float u, v;                    // 8B
    int8_t nx, ny, nz, _padN;      // 4B  - SNORM8 normal
    uint32_t _reserved0;           // 4B
    uint32_t _reserved1;           // 4B
};
static_assert(sizeof(GpuEntityVertex) == 32, "GpuEntityVertex must be 32 bytes");

// Entity part instance flags
static constexpr uint32_t kEntityFlagCutoutDiscard  = 1u << 0;
static constexpr uint32_t kEntityFlagNoBackfaceCull = 1u << 1;
static constexpr uint32_t kEntityFlagEmissive       = 1u << 2;
static constexpr uint32_t kEntityFlagTranslucent    = 1u << 3;
static constexpr uint32_t kEntityFlagSpriteUv       = 1u << 4;
static constexpr uint32_t kEntityFlagDepthBias      = 1u << 5;
static constexpr uint32_t kEntityFlagGlint          = 1u << 6;
static constexpr uint32_t kEntityFlagArmorGlint     = 1u << 7;

// 96-byte per-part instance record (affine 3x4 model-to-camera matrix + attributes + draw range + sprite UV rect).
struct GpuEntityPartInstance {
    float m00, m01, m02, m03;      // row 0 of affine model-to-camera matrix
    float m10, m11, m12, m13;      // row 1
    float m20, m21, m22, m23;      // row 2
    uint32_t tintColor;            // ARGB8 packed (MC 26.2 submit.tintedColor(): 0xAARRGGBB)
    uint32_t lightOverlay;         // (lmU & 0xFF) | ((lmV & 0xFF) << 8) | ((ovU & 0xFF) << 16) | ((ovV & 0xFF) << 24)
    uint32_t skinIndex;            // index into bindless Texture2D gSkinTex[4096] : register(t0, space1)
    uint32_t flags;                // bit0=cutoutDiscard, bit1=noBackfaceCull, bit2=emissive, bit3=translucent, bit4=spriteUv, bit5=depthBias
    uint32_t baseIndex;
    uint32_t indexCount;
    int32_t baseVertex;
    float uvU0;                    // sprite UV remap min U (used when kEntityFlagSpriteUv is set)
    float uvV0;                    // sprite UV remap min V
    float uvU1;                    // sprite UV remap max U
    float uvV1;                    // sprite UV remap max V
    uint32_t entityBiasBucket;     // 0 = none (block entities), 1..127 = per-entity clip-Z tie-breaker
};
static_assert(sizeof(GpuEntityPartInstance) == 96, "GpuEntityPartInstance must be 96 bytes");

// 80-byte per-shadow instance record.
struct GpuShadowInstance {
    float m00, m01, m02, m03;
    float m10, m11, m12, m13;
    float m20, m21, m22, m23;
    float minX, maxX, y, minZ;
    float maxZ, radius, alpha, _pad;
};
static_assert(sizeof(GpuShadowInstance) == 80, "GpuShadowInstance must be 80 bytes");

// GpuEntityFrameUniforms flags (stored as float bits, read via asuint() in HLSL)
static constexpr uint32_t kFrameFlagFlipY     = 1u << 0;
static constexpr uint32_t kFrameFlagReverseZ  = 1u << 1;
static constexpr uint32_t kFrameFlagEnableFog = 1u << 2;

// 256-byte frame CBV.
struct GpuEntityFrameUniforms {
    float viewProj[16];            // JOML column-major -> HLSL row_major float4x4
    float lightDir0[4];
    float lightDir1[4];
    float fogColor[4];
    float fogStart, fogEnd, alphaCutoff, flags;
    float entityGlintRow0[4];      // 2x3 affine UV transform row 0 (m00, m01, tx, glintAlpha); all-0 -> identity, alpha=1
    float entityGlintRow1[4];      // 2x3 affine UV transform row 1 (m10, m11, ty, 0)
    float armorGlintRow0[4];       // 2x3 affine UV transform row 0 (m00, m01, tx, glintAlpha); all-0 -> identity, alpha=1
    float armorGlintRow1[4];       // 2x3 affine UV transform row 1 (m10, m11, ty, 0)
    uint32_t _reserved[16];
};
static_assert(sizeof(GpuEntityFrameUniforms) == 256, "GpuEntityFrameUniforms must be 256 bytes");

// 24-byte ExecuteIndirect command stride (1 DWORD root constant instanceIdx + DrawIndexed).
struct GpuEntityDrawCmd {
    uint32_t instanceIdx;
    D3D12_DRAW_INDEXED_ARGUMENTS draw;
};
static_assert(sizeof(GpuEntityDrawCmd) == 24, "GpuEntityDrawCmd must be 24 bytes");

// Render pass modes for renderParts()
static constexpr int kPassOpaque        = 0;  // opaque/cutout, backface cull enabled, depth write ON
static constexpr int kPassNoCull        = 1;  // opaque/cutout, CULL_MODE_NONE, depth write ON
static constexpr int kPassTranslucent   = 2;  // alpha blend + cutout discard (0.1f), CULL_MODE_NONE, depth write ON (matches MC 26.2 ENTITY_TRANSLUCENT)
static constexpr int kPassGlintAdditive = 3;  // additive glint overlay, CULL_MODE_NONE, depth EQUAL, depth write OFF
static constexpr int kPassDecal         = 4;  // alpha-blended decal, CULL_MODE_BACK, depth bias, depth write OFF
static constexpr int kPassCutoutCull    = 5;  // cutout with backface cull enabled, depth write ON (matches MC 26.2 ENTITY_CUTOUT_CULL)

// Defaults
static constexpr int kDefaultMaxArenaVertices = 1048576;  // 1M verts = 32 MB
static constexpr int kDefaultMaxArenaIndices  = 2097152;  // 2M indices = 8 MB
static constexpr int kDefaultMaxInstances     = 65536;    // 65K parts = 6.0 MB/slot
static constexpr int kDefaultMaxShadows       = 8192;     // 8K shadows = 640 KB/slot
static constexpr uint32_t kMaxBindlessSkins   = 4096;

// ---------------------------------------------------------------------------
// Public C++ API (used by both jni_bridge_gpu_entities.cpp and dx12_bench.cpp)
// ---------------------------------------------------------------------------

// Initialize persistent GPU resources, bindless descriptor heap, root signatures & PSOs.
// Any parameter <= 0 uses its corresponding kDefault* value.
bool init(int maxArenaVertices = kDefaultMaxArenaVertices,
          int maxArenaIndices  = kDefaultMaxArenaIndices,
          int maxInstances     = kDefaultMaxInstances,
          int maxShadows       = kDefaultMaxShadows);
void shutdown();
bool isReady();

// Sub-allocate a vertex+index range from the persistent ModelPart geometry arena.
// On success, fills outVertexOffset / outIndexOffset and returns 0. Returns -1 on failure.
int allocMesh(int vertexCount, int indexCount, int64_t* outVertexOffset, int64_t* outIndexOffset);

// Fence-gated deferred free of a previously allocated geometry range.
void freeMesh(int vertexOffset, int vertexCount, int indexOffset, int indexCount);

// Stage vertex and/or index bytes into the 3-slot upload staging ring.
// Call flushMeshUploads(ctx) to record CopyBufferRegion commands onto ctx->commandList.
bool uploadMesh(const void* vertData, size_t vertByteAvail, int dstVertexOffset, int vertexCount,
                const void* idxData, size_t idxByteAvail, int dstIndexOffset, int indexCount);

// Record all queued CopyBufferRegion / static bootstrap uploads on ctx->commandList
// and transition the arena buffers to their shader/IA read states.
void flushMeshUploads(CommandContext* ctx);

// Register a Texture2D Dx12Object* (TextureView) into the 4,096-slot bindless skin table.
// Deduplicates by view handle and increments refcount. Returns slot [0..4095], or -1 on failure.
int registerSkin(Dx12Object* texView);

// Decrement refcount on a bindless skin slot; when zero, schedules fence-gated reset
// back to the 1x1 white fallback SRV and returns slot to the free list.
void unregisterSkin(int skinIndex);

// Write GpuEntityFrameUniforms (256B) to the active frame slot CBV upload buffer.
bool setFrameUniforms(CommandContext* ctx, const GpuEntityFrameUniforms& uniforms);

// Upload instances + indirect args to the active ring slot and execute a single
// ExecuteIndirect drawing all entity parts. Restores dc.drawHeap / dc.samplerHeap.
void renderParts(CommandContext* ctx, int passMode,
                 const GpuEntityPartInstance* instances, int instanceCount,
                 Dx12Object* lightmapView, bool hasDepth, bool flipY,
                 int width, int height);

// Upload shadow instances to the active ring slot and issue a single
// DrawIndexedInstanced(6, shadowCount, 0, 0, 0). Restores dc.drawHeap / dc.samplerHeap.
void renderShadows(CommandContext* ctx,
                   const GpuShadowInstance* shadows, int shadowCount,
                   Dx12Object* shadowTexView, bool hasDepth, bool flipY,
                   int width, int height);

// Diagnostics / stats
int getActiveSkinCount();
int getArenaUsedVertices();
const std::string& getLastError();

// Persistent DEFAULT VRAM section buffers for static closed block entities (chests, shulkers).
// Zero per-frame CPU->GPU instance upload when sections are unchanged; only a 16B root constant
// (gpuOffset, secOx - camX, secOy - camY, secOz - camZ) is pushed per visible section.
bool uploadStaticSection(uint64_t sectionKey, float ox, float oy, float oz, int passMode,
                         const GpuEntityPartInstance* instances, int instanceCount);
void removeStaticSection(uint64_t sectionKey);
void clearStaticSections();
void renderStaticSections(CommandContext* ctx, double camX, double camY, double camZ,
                          Dx12Object* lightmapView, bool hasDepth, bool flipY,
                          int width, int height);
int getStaticSectionCount();
int getStaticInstanceCount();

// Stable back-to-front sort of 96-byte GpuEntityPartInstance records by squared
// camera-relative translation distance (m03^2 + m13^2 + m23^2, descending).
// Supports src == dst and overlapping ranges via a reusable thread-local scratch buffer.
// When outAlreadySorted != nullptr and input is already sorted descending, sets
// *outAlreadySorted = true and skips writing to dst.
// Returns true on success, false on invalid pointers, negative count, or insufficient capacity.
bool sortTranslucentBackToFront(const uint8_t* src, size_t srcByteCap,
                                uint8_t* dst, size_t dstByteCap,
                                int count,
                                bool* outAlreadySorted = nullptr);

// Read-only view of shared geometry arena & skin table for dedicated renderers (e.g. dx12_gpu_block_entities).
struct SharedArenaInfo {
    ID3D12Resource* vertexArena = nullptr;
    ID3D12Resource* indexArena = nullptr;
    int maxVertices = 0;
    int maxIndices = 0;
    uint32_t maxSkinSlots = 0;
    bool tier1Mode = false;
    bool ready = false;
};
SharedArenaInfo getSharedArenaInfo();

// Sync command list generation, ensure bootstrap/whiteTex uploaded, and transition
// pending skins plus vertexArena/indexArena to combined read states under gState.mutex.
void prepareExternalRead(CommandContext* ctx);

// Pre-pass preparation (must run OUTSIDE an active RenderPass): runs bootstrap uploads,
// pending skin transitions, optional lightmap/shadowTex transitions, and transitions
// arenas/staticInstanceBuf/shadowIndexBuf into their read states so subsequent draws
// can record barrier-free inside an active RenderPass.
void prepareFrame(CommandContext* ctx, Dx12Object* lightmapView, Dx12Object* shadowTexView);

}  // namespace dx12mc::gpu_entities
