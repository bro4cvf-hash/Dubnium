#pragma once

// GPU-instanced D3D12 particle engine for DirectXmod (MC 26.2).
// Owns:
//   - 3-slot mapped UPLOAD instance ring (StructuredBuffer<GpuParticleInstance>)
//   - 3-slot mapped UPLOAD frame CBV ring (256B GpuParticleFrameUniforms)
//   - Dedicated SHADER_VISIBLE CBV_SRV_UAV descriptor heap (3 * 16 * 4 = 192 descriptors)
//   - 1x1 white fallback Texture2D for missing atlas/lightmap views
//   - Static point+clamp (s0) & linear+clamp (s1) samplers in root signature
//   - PSO matrix [2 (opaqueCutout, translucent)][2 (hasDepth)][2 (revZ)]
//   - Vertex-buffer-free quad rendering via SV_VertexID (DrawInstanced(6, count, 0, 0))

#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <d3d12.h>
#include <cstdint>

namespace dx12mc {
struct CommandContext;
struct Dx12Object;
}  // namespace dx12mc

namespace dx12mc::gpu_particles {

// ---------------------------------------------------------------------------
// Exact binary contracts
// ---------------------------------------------------------------------------

// 48-byte per-particle instance record.
struct GpuParticleInstance {
    float x, y, z, size;       // 16B - camera-relative position + quad half-size
    float u0, v0, u1, v1;      // 16B - atlas sprite UV bounds
    int16_t qx, qy, qz, qw;    // 8B  - snorm16 quaternion: clamp(q,-1,1)*32767
    uint32_t color;            // 4B  - ARGB8 packed (0xAARRGGBB)
    uint32_t light;            // 4B  - block | (sky << 8)
};
static_assert(sizeof(GpuParticleInstance) == 48, "GpuParticleInstance must be 48 bytes");

// GpuParticleFrameUniforms::flags bits
static constexpr uint32_t kFrameFlagFlipY    = 1u << 0;
static constexpr uint32_t kFrameFlagReverseZ = 1u << 1;
static constexpr uint32_t kFrameFlagCutout   = 1u << 2;

// 256-byte frame constant buffer.
struct GpuParticleFrameUniforms {
    float viewProj[16];        // 64B - JOML column-major -> HLSL row_major float4x4
    float alphaCutoff;         // 4B
    uint32_t flags;            // 4B  - bit0=FlipY, bit1=ReverseZ, bit2=Cutout
    uint32_t _pad[2];          // 8B
    uint32_t _reserved[44];    // 176B
};
static_assert(sizeof(GpuParticleFrameUniforms) == 256, "GpuParticleFrameUniforms must be 256 bytes");

static constexpr uint32_t kDefaultMaxParticlesPerFrame = 65536;

// ---------------------------------------------------------------------------
// Public C++ API
// ---------------------------------------------------------------------------

bool init(uint32_t maxParticlesPerFrame = kDefaultMaxParticlesPerFrame);
void shutdown();
bool isReady();
void beginFrame();
bool setFrameUniforms(CommandContext* ctx, const GpuParticleFrameUniforms& u);
bool renderBatch(CommandContext* ctx,
                 const GpuParticleInstance* instances,
                 uint32_t count,
                 Dx12Object* atlasTex,
                 Dx12Object* lightmapTex,
                 bool translucent,
                 bool hasDepth,
                 bool flipY,
                 uint32_t width,
                 uint32_t height);

// Telemetry: number of GPU Hi-Z cull compute dispatches recorded in the current frame.
uint64_t getLastCullDispatchCount();

}  // namespace dx12mc::gpu_particles
