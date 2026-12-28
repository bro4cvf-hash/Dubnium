#pragma once

// Internal constants and small POD types for dx12_gpu_terrain*.cpp.

#include "dx12_gpu_terrain.h"

#include "dx12_scene.h"

#include <wrl/client.h>

#include <cstdint>

namespace dx12mc::gpu_terrain::detail {

using Microsoft::WRL::ComPtr;

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------
inline constexpr int kDefaultMaxVertices = 8 * 1024 * 1024;  // 8M vertices (128MB @ 16B)
inline constexpr int kDefaultMaxSections = 16384;
inline constexpr uint32_t kMaxQuadsPerSectionBucket = 65536;
inline constexpr uint32_t kSharedIndexCount = kMaxQuadsPerSectionBucket * 6;
inline constexpr UINT kFrameSlots = 4;
inline constexpr UINT kHiZMipMax = 14;
inline constexpr UINT kMaxFrameUniformsPerSlot = 32;
inline constexpr UINT kMaxTransientPassTables = 16;
inline constexpr UINT kTransientTableStride = 7;
inline constexpr UINT kDescriptorsPerSlot = 160;
inline constexpr UINT kStagingSlotBytes = 16 * 1024 * 1024;  // 16 MB per slot
inline constexpr uint64_t kOverflowPoolMaxBytes = 64ull * 1024 * 1024;  // 64 MB pooled overflow cap
inline constexpr uint32_t kMaxArgsFactor = 7;  // worst-case visible buckets per section
inline constexpr uint32_t kSortFastN = 2048u;  // single-dispatch LDS bitonic sort threshold
static_assert((kSortFastN & (kSortFastN - 1u)) == 0u, "kSortFastN must be a power of 2");
static_assert(kSortFastN == 2048u, "HLSL bitonic sort shaders assume kSortN == 2048");

// Per-slot descriptor layout inside shared drawHeap partition (160 descriptors per frame slot):
//   [0..8]    Hi-Z Pass 1: t0 depthTex, u0..u5 mip 0..5, u6..u7 dummy UAV
//   [9..17]   Hi-Z Pass 2: t0 mip 5, u0..u7 mip 6..13 (unused slots dummy UAV)
//   [18..26]  Hi-Z >4K fallback: t0 src mip, u0 dst mip, u1..u7 dummy UAV
//   [27..34]  Cull pass: t0 sections, t1 hiz, t2 graphVis, u0 solidArgs, u1 cutoutArgs,
//             u2 counts (3 raw uints), u3 translucentArgs, u4 translucentSortKeys
//   [35]      Clear UAV slot for count buffer (shader-visible)
//   [36..39]  Translucent sort pass: t0 translucentArgs, t1 counts,
//             u0 translucentSortedArgs, u1 translucentSortKeys (in-place UAV)
//   [40..151] Transient pass tables: 16 * 7 contiguous SRVs per pass call
//             (indirect uses t0..t2; mesh shader uses t0..t6 including gPrevVis, gGraphVis)
//   [152..153] Two-phase Hi-Z visibility bitfield UAVs (visBitsBuf[0], visBitsBuf[1])
inline constexpr UINT kDescBaseHiZPass1 = 0;
inline constexpr UINT kDescBaseHiZPass2 = 9;
inline constexpr UINT kDescBaseHiZFallback = 18;
inline constexpr UINT kDescBaseCull = 27;
inline constexpr UINT kDescSlotCountClear = kDescBaseCull + 8;        // 35
inline constexpr UINT kDescBaseSort = kDescSlotCountClear + 1;        // 36
inline constexpr UINT kDescBaseTransient = kDescBaseSort + 4;         // 40
inline constexpr UINT kDescSlotVisUav = kDescBaseTransient + kMaxTransientPassTables * kTransientTableStride; // 152
static_assert(kDescSlotVisUav + 2 <= kDescriptorsPerSlot,
    "Descriptor layout overflows kDescriptorsPerSlot");
static_assert(kFrameSlots * kDescriptorsPerSlot <= scene::kBindlessTerrainCount,
    "gpu_terrain exceeds dx12_scene bindless terrain partition");

inline constexpr uint32_t kTlsfSlShift = 4u;
inline constexpr uint32_t kTlsfSlCount = 1u << kTlsfSlShift;  // 16
inline constexpr uint32_t kTlsfFlCount = 32u;

// ---------------------------------------------------------------------------
// Small internal POD structs
// ---------------------------------------------------------------------------

struct TlsfNode {
    int offset = 0;
    int count = 0;
    int prevFree = -1;
    int nextFree = -1;
    uint8_t fl = 0;
    uint8_t sl = 0;
    bool inUse = false;
};

struct DeferredFree {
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

struct MeshPassDescCache {
    ID3D12Resource* secRes = nullptr;
    ID3D12Resource* vertRes = nullptr;
    ID3D12Resource* hizRes = nullptr;
    UINT hizMips = 0;
    ID3D12Resource* prevVisRes = nullptr;
    ID3D12Resource* graphVisRes = nullptr;
    // Wave 5B: cached atlas/lightmap SRV handles (plus backing resource identity)
    // for both mesh (t3/t4) and indirect (t1/t2) tables to skip redundant copies.
    uint64_t meshAtlasCpuPtr = 0;
    ID3D12Resource* meshAtlasRes = nullptr;
    uint64_t meshLightmapCpuPtr = 0;
    ID3D12Resource* meshLightmapRes = nullptr;
    uint64_t indirectAtlasCpuPtr = 0;
    ID3D12Resource* indirectAtlasRes = nullptr;
    uint64_t indirectLightmapCpuPtr = 0;
    ID3D12Resource* indirectLightmapRes = nullptr;
};

}  // namespace dx12mc::gpu_terrain::detail
