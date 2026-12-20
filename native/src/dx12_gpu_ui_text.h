#pragma once

// GPU-instanced D3D12 UI & Text rendering engine for DirectXmod (MC 26.2).
// Owns:
//   - 3-slot mapped UPLOAD instance rings (StructuredBuffer<GpuGlyphInstance> & GpuUiQuadInstance)
//   - 3-slot mapped UPLOAD frame CBV ring (256B GpuUiTextFrameUniforms)
//   - Dedicated SHADER_VISIBLE CBV_SRV_UAV descriptor heap:
//       * Glyph batches: 3 * 16 * 4 = 192 descriptors
//       * UI quad batches: 3 * 16 * 1 = 48 descriptors
//       * Bindless UI texture table: 512 descriptors (Texture2D[512])
//   - 1x1 white fallback Texture2D for missing font/lightmap/UI views
//   - Vertex-buffer-free quad rendering via SV_VertexID (DrawInstanced(6, count, 0, 0))
//   - Per-instance scissor clipping in PS for UI quads (zero scissor render-pass breaks)

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <cstdint>

namespace dx12mc {
struct CommandContext;
struct Dx12Object;
}  // namespace dx12mc

namespace dx12mc::gpu_ui_text {

// ---------------------------------------------------------------------------
// Exact binary contracts
// ---------------------------------------------------------------------------

// GpuGlyphInstance::flags bits
static constexpr uint32_t kGlyphFlagSeeThroughNoDepth = 1u << 0;
static constexpr uint32_t kGlyphFlagSolidBgQuadNoTex  = 1u << 1;

// 64-byte per-glyph instance record.
struct GpuGlyphInstance {
    float ox, oy, oz;      // 12B @0:  world/camera-relative origin
    uint32_t light;        //  4B @12: packed light lmU | (lmV << 8)
    float rx, ry, rz;      // 12B @16: scaled right axis
    uint32_t flags;        //  4B @28: bit0=seeThroughNoDepth, bit1=solidBgQuadNoTex
    float ux, uy, uz;      // 12B @32: scaled up axis
    uint32_t color;        //  4B @44: ARGB8 color
    float u0, v0, u1, v1;  // 16B @48: glyph atlas UV bounds
};
static_assert(sizeof(GpuGlyphInstance) == 64, "GpuGlyphInstance must be 64 bytes");

// GpuUiQuadInstance::flags bits
static constexpr uint32_t kUiFlagSolidNoTex       = 1u << 0;
static constexpr uint32_t kUiFlagAlphaCutout      = 1u << 1;
static constexpr uint32_t kUiFlagVerticalGradient = 1u << 2;
static constexpr uint32_t kUiFlagLinearSample     = 1u << 3;

// 64-byte per-UI-quad instance record.
struct GpuUiQuadInstance {
    float x0, y0, x1, y1;                   // 16B @0:  screen pixel coords
    float u0, v0, u1, v1;                   // 16B @16: UV bounds
    int32_t scMinX, scMinY, scMaxX, scMaxY; // 16B @32: per-instance scissor rect tested via clip() in PS
    uint32_t color, texSlot, flags, colorBottom; // 16B @48: ARGB8 top color, bindless SRV slot [0..511], flags, ARGB8 bottom color
};
static_assert(sizeof(GpuUiQuadInstance) == 64, "GpuUiQuadInstance must be 64 bytes");

// GpuUiTextFrameUniforms::flags bits
static constexpr uint32_t kFrameFlagFlipY    = 1u << 0;
static constexpr uint32_t kFrameFlagReverseZ = 1u << 1;

// 256-byte frame constant buffer.
struct GpuUiTextFrameUniforms {
    float viewProj[16];                              //  64B @0:  3D viewProj for glyphs
    float screenW, screenH, invScreenW, invScreenH;  //  16B @64: for 2D HUD NDC conversion
    uint32_t flags;                                  //   4B @80: bit0=FlipY, bit1=ReverseZ
    uint32_t _pad[3];                                //  12B @84
    uint32_t _reserved[40];                          // 160B @96
};
static_assert(sizeof(GpuUiTextFrameUniforms) == 256, "GpuUiTextFrameUniforms must be 256 bytes");

static constexpr uint32_t kDefaultMaxGlyphs = 65536;
static constexpr uint32_t kDefaultMaxUiQuads = 32768;
static constexpr uint32_t kMaxUiTextures = 512;

// ---------------------------------------------------------------------------
// Public C++ API
// ---------------------------------------------------------------------------

bool init(uint32_t maxGlyphs = kDefaultMaxGlyphs, uint32_t maxUiQuads = kDefaultMaxUiQuads);
void shutdown();
bool isReady();
void beginFrame();

uint32_t registerUiTex(Dx12Object* texView);
void clearUiTexCache();

bool setFrameUniforms(CommandContext* ctx, const GpuUiTextFrameUniforms& u);

bool renderGlyphs(CommandContext* ctx,
                  const GpuGlyphInstance* glyphs,
                  uint32_t count,
                  Dx12Object* fontTex,
                  Dx12Object* lightmapTex,
                  bool seeThrough,
                  bool hasDepth,
                  bool flipY,
                  uint32_t width,
                  uint32_t height);

bool renderUiQuads(CommandContext* ctx,
                   const GpuUiQuadInstance* quads,
                   uint32_t count,
                   uint32_t width,
                   uint32_t height,
                   bool hasDepth = false);

}  // namespace dx12mc::gpu_ui_text

namespace gut = dx12mc::gpu_ui_text;
