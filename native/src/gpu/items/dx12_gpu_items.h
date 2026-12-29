#pragma once

// GPU-instanced, vertex-pulling D3D12 dropped-item engine for DirectXmod (MC 26.2).
// Owns:
//   - Persistent item geometry arena (DEFAULT heap VB + R32_UINT IB) with
//     coalescing free-list sub-allocators and fence-gated deferred frees
//   - 3-slot mapped UPLOAD staging ring for mesh uploads
//   - 3-slot mapped UPLOAD instance ring (StructuredBuffer<GpuItemInstance>)
//   - 3-slot mapped UPLOAD frame CBV ring (256B GpuItemFrameUniforms)
//   - Dedicated SHADER_VISIBLE CBV_SRV_UAV descriptor heap
//   - 1x1 white fallback Texture2D for missing atlas/lightmap views
//   - Static samplers: s0 (point+clamp), s1 (linear+clamp), s2 (linear+wrap glint)
//   - Vertex-pulling buckets (<=36, <=96, <=256 indices via DrawInstanced)
//     plus >256 mega-item fallback (DrawIndexedInstanced)
//   - PSO matrix [4 (opaque, cutout, translucent, glint)][2 (hasDepth)][2 (revZ)][2 (pull, mega)]

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <cstddef>
#include <cstdint>

namespace dx12mc {
struct CommandContext;
struct Dx12Object;
}  // namespace dx12mc

namespace dx12mc::gpu_items {

// ---------------------------------------------------------------------------
// Exact binary contracts
// ---------------------------------------------------------------------------

// 32-byte baked item vertex.
struct GpuItemVertex {
    float px, py, pz;          // 12B - local item space in blocks
    float u, v;                // 8B  - atlas UV
    int8_t nx, ny, nz, _padN;  // 4B  - SNORM8 normal
    uint32_t color;            // 4B  - RGBA8 base color (multiplied by inst.tintColor)
    uint32_t _reserved;        // 4B
};
static_assert(sizeof(GpuItemVertex) == 32, "GpuItemVertex must be 32 bytes");

// GpuItemInstance::flags bits
static constexpr uint32_t kItemFlagCutoutDiscard  = 1u << 0;
static constexpr uint32_t kItemFlagNoBackfaceCull = 1u << 1;
static constexpr uint32_t kItemFlagTranslucent    = 1u << 2;
static constexpr uint32_t kItemFlagGlint          = 1u << 3;

// 80-byte per-item instance record.
struct GpuItemInstance {
    float m00, m01, m02, m03;  // 16B - row 0 of 3x4 affine camera-relative pose
    float m10, m11, m12, m13;  // 16B - row 1
    float m20, m21, m22, m23;  // 16B - row 2
    uint32_t tintColor;        // 4B  - ARGB8 (0xAARRGGBB)
    uint32_t lightOverlay;     // 4B  - lmU | lmV<<8 | ovU<<16 | ovV<<24
    uint32_t flags;            // 4B  - bit0=CutoutDiscard, bit1=NoBackfaceCull, bit2=Translucent, bit3=Glint
    uint32_t baseIndex;        // 4B  - index offset in persistent index arena
    uint32_t indexCount;       // 4B  - number of indices to draw
    int32_t baseVertex;        // 4B  - base vertex offset in persistent vertex arena
    uint32_t _pad[2];          // 8B
};
static_assert(sizeof(GpuItemInstance) == 80, "GpuItemInstance must be 80 bytes");

// GpuItemFrameUniforms::flags bits
static constexpr uint32_t kFrameFlagFlipY    = 1u << 0;
static constexpr uint32_t kFrameFlagReverseZ = 1u << 1;

// 256-byte frame constant buffer.
struct GpuItemFrameUniforms {
    float viewProj[16];        // 64B @0   - JOML column-major -> HLSL row_major float4x4
    float lightDir0[4];        // 16B @64
    float lightDir1[4];        // 16B @80
    float glintTransform[4];   // 16B @96  - offsetX, offsetY, scaleX, scaleY
    float alphaCutoff;         // 4B  @112
    uint32_t flags;            // 4B  @116 - bit0=FlipY, bit1=ReverseZ
    uint32_t _pad[2];          // 8B  @120
    float glintRow0[4];        // 16B @128 - (m00, m01, tx, glintStrength); all-0 -> fallback
    float glintRow1[4];        // 16B @144 - (m10, m11, ty, 0)
    uint32_t _reserved[24];    // 96B @160
};
static_assert(sizeof(GpuItemFrameUniforms) == 256, "GpuItemFrameUniforms must be 256 bytes");
static_assert(offsetof(GpuItemFrameUniforms, glintRow0) == 128, "glintRow0 offset mismatch");
static_assert(offsetof(GpuItemFrameUniforms, glintRow1) == 144, "glintRow1 offset mismatch");

// Render passes
static constexpr int kPassOpaque      = 0;
static constexpr int kPassCutout      = 1;
static constexpr int kPassTranslucent = 2;
static constexpr int kPassGlint       = 3;

// Defaults
static constexpr uint32_t kDefaultMaxVerts     = 524288;
static constexpr uint32_t kDefaultMaxIndices   = 1048576;
static constexpr uint32_t kDefaultMaxInstances = 32768;

// ---------------------------------------------------------------------------
// Public C++ API
// ---------------------------------------------------------------------------

bool init(uint32_t maxVerts = kDefaultMaxVerts,
          uint32_t maxIndices = kDefaultMaxIndices,
          uint32_t maxInstances = kDefaultMaxInstances);
void shutdown();
bool isReady();
bool isUsingSharedArena();
void beginFrame();

// Sub-allocate a vertex+index range from the persistent item geometry arena.
// Returns 0 on success, <0 on OOM or invalid arguments.
int allocMesh(uint32_t vertCount, uint32_t idxCount,
              uint32_t* outBaseVertex, uint32_t* outBaseIndex);

// Stage vertex and/or index data into the 3-slot upload staging ring.
// Call flushUploads(ctx) outside a render pass to record CopyBufferRegion commands.
bool uploadMesh(const GpuItemVertex* verts, uint32_t baseVertex, uint32_t vertCount,
                const uint32_t* indices, uint32_t baseIndex, uint32_t idxCount);

// Fence-gated deferred free of a previously allocated geometry range.
void freeMesh(uint32_t baseVertex, uint32_t vertCount,
              uint32_t baseIndex, uint32_t idxCount);

// Record all queued CopyBufferRegion commands onto ctx->commandList and transition
// the arena buffers to their combined SRV+IA read states. Call outside render pass.
bool flushUploads(CommandContext* ctx);

// Write GpuItemFrameUniforms (256B) to the active frame slot CBV upload buffer.
bool setFrameUniforms(CommandContext* ctx, const GpuItemFrameUniforms& u);

// Render a batch of item instances for the given pass.
// Restores dc.drawHeap / dc.samplerHeap and invalidates command state caches.
bool renderPass(CommandContext* ctx, int pass,
                const GpuItemInstance* instances, uint32_t count,
                Dx12Object* atlasTex, Dx12Object* lightmapTex,
                bool hasDepth, bool flipY,
                uint32_t width, uint32_t height);

}  // namespace dx12mc::gpu_items
