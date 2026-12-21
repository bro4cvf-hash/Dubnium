#pragma once

// Stateless GPU-driven D3D12 weather (rain & snow columns) engine for DirectXmod (MC 26.2).
// Owns:
//   - 3-slot mapped UPLOAD column ring (StructuredBuffer<GpuWeatherColumn>)
//   - 3-slot mapped UPLOAD frame CBV ring (256B GpuWeatherFrameUniforms)
//   - Dedicated SHADER_VISIBLE CBV_SRV_UAV descriptor heap (3 * 16 * 4 = 192 descriptors)
//   - 1x1 white fallback Texture2D for missing weather/lightmap views
//   - Static linear+wrap (s0) & linear+clamp (s1) samplers in root signature
//   - PSO matrix [2 (hasDepth)][2 (revZ)] (alpha blend, depth write off, cull none)
//   - Vertex-buffer-free camera-facing vertical quad ribbons via SV_VertexID

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <cstdint>

namespace dx12mc {
struct CommandContext;
struct Dx12Object;
}  // namespace dx12mc

namespace dx12mc::gpu_weather {

// ---------------------------------------------------------------------------
// Exact binary contracts
// ---------------------------------------------------------------------------

// GpuWeatherColumn::flags bits
static constexpr uint32_t kWeatherFlagSnow = 1u << 0;

// 32-byte per-column weather instance record.
struct GpuWeatherColumn {
    float x, z;              // 8B @0:  camera-relative column center X/Z
    float yMin, yMax;        // 8B @8:  column vertical span, camera-relative
    float uOffset, vOffset;  // 8B @16: UV scroll / seed offset
    uint32_t color;          // 4B @24: ARGB8 tint/alpha
    uint32_t flags;          // 4B @28: bit0=snow, bit1..31=pad
};
static_assert(sizeof(GpuWeatherColumn) == 32, "GpuWeatherColumn must be 32 bytes");

// GpuWeatherFrameUniforms::flags bits
static constexpr uint32_t kFrameFlagFlipY    = 1u << 0;
static constexpr uint32_t kFrameFlagReverseZ = 1u << 1;

// 256-byte frame constant buffer.
struct GpuWeatherFrameUniforms {
    float viewProj[16];              //  64B @0:  JOML column-major -> HLSL row_major float4x4
    float time, rainLevel, alphaScale; // 12B @64
    uint32_t flags;                  //   4B @76: bit0=FlipY, bit1=ReverseZ
    float camPosX, camPosY, camPosZ, _pad; // 16B @80
    uint32_t _reserved[40];          // 160B @96
};
static_assert(sizeof(GpuWeatherFrameUniforms) == 256, "GpuWeatherFrameUniforms must be 256 bytes");

static constexpr uint32_t kDefaultMaxColumns = 16384;

// ---------------------------------------------------------------------------
// Public C++ API
// ---------------------------------------------------------------------------

bool init(uint32_t maxColumns = kDefaultMaxColumns);
void shutdown();
bool isReady();
void beginFrame();
bool setFrameUniforms(CommandContext* ctx, const GpuWeatherFrameUniforms& u);
bool renderColumns(CommandContext* ctx,
                   const GpuWeatherColumn* cols,
                   uint32_t count,
                   Dx12Object* weatherTex,
                   Dx12Object* lightmapTex,
                   bool hasDepth,
                   bool flipY,
                   uint32_t width,
                   uint32_t height);

}  // namespace dx12mc::gpu_weather

namespace gw = dx12mc::gpu_weather;
