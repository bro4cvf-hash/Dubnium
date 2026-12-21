// GPU-driven D3D12 terrain engine implementation for DirectXmod (MC 26.2).
// Owns persistent mega-arena vertex buffer, shared static quad index buffer,
// 3-slot mapped upload staging ring, section descriptor buffer, reverse-Z MIN
// Hi-Z depth pyramid, cs_5_1 frustum/Hi-Z/bucket culling, and ExecuteIndirect
// graphics pipelines.

#include "dx12_gpu_terrain.h"

#include "dx12_device.h"
#include "dx12_gpu_terrain_mesh.h"
#include "dx12_pso_cache.h"
#include "dx12_scene.h"

#include <d3dcompiler.h>
#include <wrl/client.h>

#include <algorithm>
#include <atomic>
#include <cassert>
#include <climits>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace dx12mc::gpu_terrain {

using Microsoft::WRL::ComPtr;

namespace {

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------
static constexpr int kDefaultMaxVertices = 8 * 1024 * 1024;  // 8M vertices (128MB @ 16B)
static constexpr int kDefaultMaxSections = 16384;
static constexpr uint32_t kMaxQuadsPerSectionBucket = 65536;
static constexpr uint32_t kSharedIndexCount = kMaxQuadsPerSectionBucket * 6;
static constexpr UINT kFrameSlots = 4;
static constexpr UINT kHiZMipMax = 14;
static constexpr UINT kMaxFrameUniformsPerSlot = 32;
static constexpr UINT kMaxTransientPassTables = 24;
static constexpr UINT kDescriptorsPerSlot = 160;
static constexpr UINT kStagingSlotBytes = 16 * 1024 * 1024;  // 16 MB per slot
static constexpr uint64_t kOverflowPoolMaxBytes = 64ull * 1024 * 1024;  // 64 MB pooled overflow cap
static constexpr uint32_t kMaxArgsFactor = 7;  // worst-case visible buckets per section
static constexpr uint32_t kSortFastN = 2048u;  // single-dispatch LDS bitonic sort threshold
static_assert((kSortFastN & (kSortFastN - 1u)) == 0u, "kSortFastN must be a power of 2");
static_assert(kSortFastN == 2048u, "HLSL bitonic sort shaders assume kSortN == 2048");

// Per-slot descriptor layout inside shared drawHeap partition (160 descriptors per frame slot):
//   [0..8]    Hi-Z Pass 1: t0 depthTex, u0..u5 mip 0..5, u6..u7 dummy UAV
//   [9..17]   Hi-Z Pass 2: t0 mip 5, u0..u7 mip 6..13 (unused slots dummy UAV)
//   [18..26]  Hi-Z >4K fallback: t0 src mip, u0 dst mip, u1..u7 dummy UAV
//   [28..34]  Cull pass: t0 sections, t1 hiz, u0 solidArgs, u1 cutoutArgs,
//             u2 counts (3 raw uints), u3 translucentArgs, u4 translucentSortKeys
//   [35]      Clear UAV slot for count buffer (shader-visible)
//   [36..39]  Translucent sort pass: t0 translucentArgs, t1 counts,
//             u0 translucentSortedArgs, u1 translucentSortKeys (in-place UAV)
//   [40..159] Transient pass tables: 24 * 5 contiguous SRVs per pass call
//             (indirect uses t0..t2; mesh shader uses t0..t4)
static constexpr UINT kDescBaseHiZPass1 = 0;
static constexpr UINT kDescBaseHiZPass2 = 9;
static constexpr UINT kDescBaseHiZFallback = 18;
static constexpr UINT kDescBaseCull = kHiZMipMax * 2;                 // 28
static constexpr UINT kDescSlotCountClear = kDescBaseCull + 7;        // 35
static constexpr UINT kDescBaseSort = kDescSlotCountClear + 1;        // 36
static constexpr UINT kDescBaseTransient = kDescBaseSort + 4;         // 40
static_assert(kDescBaseTransient + kMaxTransientPassTables * 5 <= kDescriptorsPerSlot,
    "Descriptor layout overflows kDescriptorsPerSlot");
static_assert(kFrameSlots * kDescriptorsPerSlot <= scene::kBindlessTerrainCount,
    "gpu_terrain exceeds dx12_scene bindless terrain partition");

// ---------------------------------------------------------------------------
// HLSL Shaders (compiled via D3DCompile sm_5_1)
// ---------------------------------------------------------------------------

// 2-Pass LDS Hi-Z pyramid builder (cs_5_1, zero DXIL dependency):
//   Pass 1: copies depth -> mip 0 and reduces mips 1..5 in groupshared memory.
//           100% conservative odd-dimension border handling via gSrc tail fold.
//   Pass 2: single-group (1,1,1) reduction of mip 5 -> mips 6..13 for all
//           resolutions up to 4096x4096 (mip 6 <= 64x64).
static const char* kHiZPass1Cs = R"(
cbuffer HiZParams : register(b1) {
    uint srcW;
    uint srcH;
    uint dst0W;
    uint dst0H;
    uint isReverseZ;
    uint outMipCount;
};
Texture2D<float> gSrc : register(t0);
RWTexture2D<float> gDst0 : register(u0);
RWTexture2D<float> gDst1 : register(u1);
RWTexture2D<float> gDst2 : register(u2);
RWTexture2D<float> gDst3 : register(u3);
RWTexture2D<float> gDst4 : register(u4);
RWTexture2D<float> gDst5 : register(u5);

groupshared float sDepth[16][16];

float reduce2(float a, float b) {
    return (isReverseZ != 0u) ? min(a, b) : max(a, b);
}

float loadSrcClamped(uint x, uint y) {
    return gSrc.Load(int3(min(x, srcW - 1u), min(y, srcH - 1u), 0));
}

float foldExtraBorder(float d, uint ox, uint oy, uint mipW, uint mipH, uint shift) {
    uint loX = ox << shift;
    uint loY = oy << shift;
    uint hiX = min(dst0W, (ox + 1u) << shift);
    uint hiY = min(dst0H, (oy + 1u) << shift);
    bool extX = (ox + 1u == mipW) && (hiX < dst0W);
    bool extY = (oy + 1u == mipH) && (hiY < dst0H);
    if (extX) {
        for (uint y = loY; y < hiY; ++y) {
            for (uint x = hiX; x < dst0W; ++x) {
                d = reduce2(d, loadSrcClamped(x, y));
            }
        }
    }
    if (extY) {
        for (uint y = hiY; y < dst0H; ++y) {
            for (uint x = loX; x < hiX; ++x) {
                d = reduce2(d, loadSrcClamped(x, y));
            }
        }
    }
    if (extX && extY) {
        for (uint y = hiY; y < dst0H; ++y) {
            for (uint x = hiX; x < dst0W; ++x) {
                d = reduce2(d, loadSrcClamped(x, y));
            }
        }
    }
    return d;
}

[numthreads(16, 16, 1)]
void main(uint3 gid : SV_GroupID, uint3 gtid : SV_GroupThreadID) {
    uint lx = gtid.x;
    uint ly = gtid.y;
    uint bx = gid.x * 32u + lx * 2u;
    uint by = gid.y * 32u + ly * 2u;

    float d00 = loadSrcClamped(bx,      by);
    float d10 = loadSrcClamped(bx + 1u, by);
    float d01 = loadSrcClamped(bx,      by + 1u);
    float d11 = loadSrcClamped(bx + 1u, by + 1u);
    if (bx < dst0W && by < dst0H)           gDst0[uint2(bx,      by)]      = d00;
    if (bx + 1u < dst0W && by < dst0H)      gDst0[uint2(bx + 1u, by)]      = d10;
    if (bx < dst0W && by + 1u < dst0H)      gDst0[uint2(bx,      by + 1u)] = d01;
    if (bx + 1u < dst0W && by + 1u < dst0H) gDst0[uint2(bx + 1u, by + 1u)] = d11;

    if (outMipCount <= 1u) return;

    uint m1W = max(1u, dst0W >> 1u);
    uint m1H = max(1u, dst0H >> 1u);
    uint ox1 = gid.x * 16u + lx;
    uint oy1 = gid.y * 16u + ly;
    float d1 = reduce2(reduce2(d00, d10), reduce2(d01, d11));
    if (ox1 < m1W && oy1 < m1H) {
        d1 = foldExtraBorder(d1, ox1, oy1, m1W, m1H, 1u);
        gDst1[uint2(ox1, oy1)] = d1;
    }
    sDepth[ly][lx] = d1;
    GroupMemoryBarrierWithGroupSync();

    if (outMipCount <= 2u) return;

    uint m2W = max(1u, m1W >> 1u);
    uint m2H = max(1u, m1H >> 1u);
    if ((lx & 1u) == 0u && (ly & 1u) == 0u) {
        float d2 = reduce2(
            reduce2(sDepth[ly][lx],      sDepth[ly][lx + 1u]),
            reduce2(sDepth[ly + 1u][lx], sDepth[ly + 1u][lx + 1u]));
        uint ox2 = ox1 >> 1u;
        uint oy2 = oy1 >> 1u;
        if (ox2 < m2W && oy2 < m2H) {
            d2 = foldExtraBorder(d2, ox2, oy2, m2W, m2H, 2u);
            gDst2[uint2(ox2, oy2)] = d2;
        }
        sDepth[ly][lx] = d2;
    }
    GroupMemoryBarrierWithGroupSync();

    if (outMipCount <= 3u) return;

    uint m3W = max(1u, m2W >> 1u);
    uint m3H = max(1u, m2H >> 1u);
    if ((lx & 3u) == 0u && (ly & 3u) == 0u) {
        float d3 = reduce2(
            reduce2(sDepth[ly][lx],      sDepth[ly][lx + 2u]),
            reduce2(sDepth[ly + 2u][lx], sDepth[ly + 2u][lx + 2u]));
        uint ox3 = ox1 >> 2u;
        uint oy3 = oy1 >> 2u;
        if (ox3 < m3W && oy3 < m3H) {
            d3 = foldExtraBorder(d3, ox3, oy3, m3W, m3H, 3u);
            gDst3[uint2(ox3, oy3)] = d3;
        }
        sDepth[ly][lx] = d3;
    }
    GroupMemoryBarrierWithGroupSync();

    if (outMipCount <= 4u) return;

    uint m4W = max(1u, m3W >> 1u);
    uint m4H = max(1u, m3H >> 1u);
    if ((lx & 7u) == 0u && (ly & 7u) == 0u) {
        float d4 = reduce2(
            reduce2(sDepth[ly][lx],      sDepth[ly][lx + 4u]),
            reduce2(sDepth[ly + 4u][lx], sDepth[ly + 4u][lx + 4u]));
        uint ox4 = ox1 >> 3u;
        uint oy4 = oy1 >> 3u;
        if (ox4 < m4W && oy4 < m4H) {
            d4 = foldExtraBorder(d4, ox4, oy4, m4W, m4H, 4u);
            gDst4[uint2(ox4, oy4)] = d4;
        }
        sDepth[ly][lx] = d4;
    }
    GroupMemoryBarrierWithGroupSync();

    if (outMipCount <= 5u) return;

    uint m5W = max(1u, m4W >> 1u);
    uint m5H = max(1u, m4H >> 1u);
    if (lx == 0u && ly == 0u) {
        float d5 = reduce2(
            reduce2(sDepth[0][0], sDepth[0][8]),
            reduce2(sDepth[8][0], sDepth[8][8]));
        uint ox5 = ox1 >> 4u;
        uint oy5 = oy1 >> 4u;
        if (ox5 < m5W && oy5 < m5H) {
            d5 = foldExtraBorder(d5, ox5, oy5, m5W, m5H, 5u);
            gDst5[uint2(ox5, oy5)] = d5;
        }
    }
}
)";

static const char* kHiZPass2Cs = R"(
cbuffer HiZParams : register(b1) {
    uint srcW;
    uint srcH;
    uint dst0W;
    uint dst0H;
    uint isReverseZ;
    uint outMipCount;
};
Texture2D<float> gSrc : register(t0);
RWTexture2D<float> gDst0 : register(u0);
RWTexture2D<float> gDst1 : register(u1);
RWTexture2D<float> gDst2 : register(u2);
RWTexture2D<float> gDst3 : register(u3);
RWTexture2D<float> gDst4 : register(u4);
RWTexture2D<float> gDst5 : register(u5);
RWTexture2D<float> gDst6 : register(u6);
RWTexture2D<float> gDst7 : register(u7);

groupshared float sA[64][64];
groupshared float sB[32][32];

float reduce2(float a, float b) {
    return (isReverseZ != 0u) ? min(a, b) : max(a, b);
}

float loadSrcClamped(uint x, uint y) {
    return gSrc.Load(int3(min(x, srcW - 1u), min(y, srcH - 1u), 0));
}

float reduceLdsA(uint ox, uint oy, uint pw, uint ph) {
    uint sx = ox * 2u;
    uint sy = oy * 2u;
    uint sx1 = min(sx + 1u, pw - 1u);
    uint sy1 = min(sy + 1u, ph - 1u);
    float d = reduce2(
        reduce2(sA[sy][sx],  sA[sy][sx1]),
        reduce2(sA[sy1][sx], sA[sy1][sx1]));
    uint nw = max(1u, pw >> 1u);
    uint nh = max(1u, ph >> 1u);
    bool oddX = ((pw & 1u) != 0u) && (ox == nw - 1u) && (sx + 2u < pw);
    bool oddY = ((ph & 1u) != 0u) && (oy == nh - 1u) && (sy + 2u < ph);
    if (oddX) {
        d = reduce2(d, reduce2(sA[sy][sx + 2u], sA[sy1][sx + 2u]));
    }
    if (oddY) {
        d = reduce2(d, reduce2(sA[sy + 2u][sx], sA[sy + 2u][sx1]));
        if (oddX) d = reduce2(d, sA[sy + 2u][sx + 2u]);
    }
    return d;
}

float reduceLdsB(uint ox, uint oy, uint pw, uint ph) {
    uint sx = ox * 2u;
    uint sy = oy * 2u;
    uint sx1 = min(sx + 1u, pw - 1u);
    uint sy1 = min(sy + 1u, ph - 1u);
    float d = reduce2(
        reduce2(sB[sy][sx],  sB[sy][sx1]),
        reduce2(sB[sy1][sx], sB[sy1][sx1]));
    uint nw = max(1u, pw >> 1u);
    uint nh = max(1u, ph >> 1u);
    bool oddX = ((pw & 1u) != 0u) && (ox == nw - 1u) && (sx + 2u < pw);
    bool oddY = ((ph & 1u) != 0u) && (oy == nh - 1u) && (sy + 2u < ph);
    if (oddX) {
        d = reduce2(d, reduce2(sB[sy][sx + 2u], sB[sy1][sx + 2u]));
    }
    if (oddY) {
        d = reduce2(d, reduce2(sB[sy + 2u][sx], sB[sy + 2u][sx1]));
        if (oddX) d = reduce2(d, sB[sy + 2u][sx + 2u]);
    }
    return d;
}

[numthreads(16, 16, 1)]
void main(uint3 gtid : SV_GroupThreadID) {
    for (uint y = gtid.y; y < dst0H; y += 16u) {
        for (uint x = gtid.x; x < dst0W; x += 16u) {
            uint sx = x * 2u;
            uint sy = y * 2u;
            uint sx1 = min(sx + 1u, srcW - 1u);
            uint sy1 = min(sy + 1u, srcH - 1u);
            float d = reduce2(
                reduce2(loadSrcClamped(sx, sy),  loadSrcClamped(sx1, sy)),
                reduce2(loadSrcClamped(sx, sy1), loadSrcClamped(sx1, sy1)));
            bool oddX = ((srcW & 1u) != 0u) && (x == dst0W - 1u) && (sx + 2u < srcW);
            bool oddY = ((srcH & 1u) != 0u) && (y == dst0H - 1u) && (sy + 2u < srcH);
            if (oddX) {
                d = reduce2(d, reduce2(loadSrcClamped(sx + 2u, sy), loadSrcClamped(sx + 2u, sy1)));
            }
            if (oddY) {
                d = reduce2(d, reduce2(loadSrcClamped(sx, sy + 2u), loadSrcClamped(sx1, sy + 2u)));
                if (oddX) d = reduce2(d, loadSrcClamped(sx + 2u, sy + 2u));
            }
            gDst0[uint2(x, y)] = d;
            sA[y][x] = d;
        }
    }
    GroupMemoryBarrierWithGroupSync();

    uint pw = dst0W, ph = dst0H;
    // Unrolled levels 1..7 so FXC never sees GroupMemoryBarrierWithGroupSync()
    // inside a dynamic loop (fixes error X3663 on D3DCompile cs_5_1).
    if (outMipCount > 1u) {
        uint nw = max(1u, pw >> 1u), nh = max(1u, ph >> 1u);
        for (uint y = gtid.y; y < nh; y += 16u)
            for (uint x = gtid.x; x < nw; x += 16u) {
                float d = reduceLdsA(x, y, pw, ph);
                gDst1[uint2(x, y)] = d;
                sB[y][x] = d;
            }
        pw = nw; ph = nh;
    }
    GroupMemoryBarrierWithGroupSync();
    if (outMipCount > 2u) {
        uint nw = max(1u, pw >> 1u), nh = max(1u, ph >> 1u);
        for (uint y = gtid.y; y < nh; y += 16u)
            for (uint x = gtid.x; x < nw; x += 16u) {
                float d = reduceLdsB(x, y, pw, ph);
                gDst2[uint2(x, y)] = d;
                sA[y][x] = d;
            }
        pw = nw; ph = nh;
    }
    GroupMemoryBarrierWithGroupSync();
    if (outMipCount > 3u) {
        uint nw = max(1u, pw >> 1u), nh = max(1u, ph >> 1u);
        for (uint y = gtid.y; y < nh; y += 16u)
            for (uint x = gtid.x; x < nw; x += 16u) {
                float d = reduceLdsA(x, y, pw, ph);
                gDst3[uint2(x, y)] = d;
                sB[y][x] = d;
            }
        pw = nw; ph = nh;
    }
    GroupMemoryBarrierWithGroupSync();
    if (outMipCount > 4u) {
        uint nw = max(1u, pw >> 1u), nh = max(1u, ph >> 1u);
        for (uint y = gtid.y; y < nh; y += 16u)
            for (uint x = gtid.x; x < nw; x += 16u) {
                float d = reduceLdsB(x, y, pw, ph);
                gDst4[uint2(x, y)] = d;
                sA[y][x] = d;
            }
        pw = nw; ph = nh;
    }
    GroupMemoryBarrierWithGroupSync();
    if (outMipCount > 5u) {
        uint nw = max(1u, pw >> 1u), nh = max(1u, ph >> 1u);
        for (uint y = gtid.y; y < nh; y += 16u)
            for (uint x = gtid.x; x < nw; x += 16u) {
                float d = reduceLdsA(x, y, pw, ph);
                gDst5[uint2(x, y)] = d;
                sB[y][x] = d;
            }
        pw = nw; ph = nh;
    }
    GroupMemoryBarrierWithGroupSync();
    if (outMipCount > 6u) {
        uint nw = max(1u, pw >> 1u), nh = max(1u, ph >> 1u);
        for (uint y = gtid.y; y < nh; y += 16u)
            for (uint x = gtid.x; x < nw; x += 16u) {
                float d = reduceLdsB(x, y, pw, ph);
                gDst6[uint2(x, y)] = d;
                sA[y][x] = d;
            }
        pw = nw; ph = nh;
    }
    GroupMemoryBarrierWithGroupSync();
    if (outMipCount > 7u) {
        uint nw = max(1u, pw >> 1u), nh = max(1u, ph >> 1u);
        for (uint y = gtid.y; y < nh; y += 16u)
            for (uint x = gtid.x; x < nw; x += 16u) {
                float d = reduceLdsA(x, y, pw, ph);
                gDst7[uint2(x, y)] = d;
            }
    }
}
)";

// Fallback single-mip conservative downsample for resolutions > 4096x4096.
static const char* kHiZDownsampleCs = R"(
cbuffer HiZParams : register(b1) {
    uint srcW;
    uint srcH;
    uint dstW;
    uint dstH;
    uint isReverseZ;
    uint outMipCount;
};
Texture2D<float> gSrc : register(t0);
RWTexture2D<float> gDst : register(u0);

float reduce2(float a, float b) {
    return (isReverseZ != 0u) ? min(a, b) : max(a, b);
}

[numthreads(8, 8, 1)]
void main(uint3 dtid : SV_DispatchThreadID) {
    if (dtid.x >= dstW || dtid.y >= dstH) return;
    uint sx = dtid.x * 2;
    uint sy = dtid.y * 2;
    uint sx1 = min(sx + 1, srcW - 1);
    uint sy1 = min(sy + 1, srcH - 1);
    float d = reduce2(
        reduce2(gSrc.Load(int3(sx, sy, 0)),  gSrc.Load(int3(sx1, sy, 0))),
        reduce2(gSrc.Load(int3(sx, sy1, 0)), gSrc.Load(int3(sx1, sy1, 0)))
    );
    if ((srcW & 1u) != 0u && dtid.x == dstW - 1) {
        uint sx2 = min(sx + 2, srcW - 1);
        d = reduce2(d, reduce2(gSrc.Load(int3(sx2, sy, 0)), gSrc.Load(int3(sx2, sy1, 0))));
    }
    if ((srcH & 1u) != 0u && dtid.y == dstH - 1) {
        uint sy2 = min(sy + 2, srcH - 1);
        d = reduce2(d, reduce2(gSrc.Load(int3(sx, sy2, 0)), gSrc.Load(int3(sx1, sy2, 0))));
        if ((srcW & 1u) != 0u && dtid.x == dstW - 1) {
            uint sx2 = min(sx + 2, srcW - 1);
            d = reduce2(d, gSrc.Load(int3(sx2, sy2, 0)));
        }
    }
    gDst[dtid.xy] = d;
}
)";

static const char* kCullCs = R"(
struct GpuSectionDesc {
    int secX;
    int secY;
    int secZ;
    uint flags;
    float localMinX;
    float localMinY;
    float localMinZ;
    uint solidBucketMask;
    float localMaxX;
    float localMaxY;
    float localMaxZ;
    uint cutoutBucketMask;
    uint solidBucketVertexStart[7];
    uint solidBucketQuadCount[7];
    uint cutoutBucketVertexStart[7];
    uint cutoutBucketQuadCount[7];
    uint translucentVertexStart;
    uint translucentQuadCount;
    uint _tPad0;
    uint _tPad1;
};

struct GpuTerrainDrawCmd {
    uint sectionIdx;
    uint indexCountPerInstance;
    uint instanceCount;
    uint startIndexLocation;
    int baseVertexLocation;
    uint startInstanceLocation;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 frustumPlanes[6];
    int camSecX;
    int camSecY;
    int camSecZ;
    float camFracX;
    float camFracY;
    float camFracZ;
    float nearPlane;
    float farPlane;
    float hizWidth;
    float hizHeight;
    float invHizWidth;
    float invHizHeight;
    uint hizMipCount;
    uint sectionCount;
    uint maxSolidArgs;
    uint maxCutoutArgs;
    float4 fogColor;
    float fogStart;
    float fogEnd;
    float alphaCutoff;
    float flagsRaw;
};

cbuffer CullConst : register(b1) {
    uint maxTranslucentArgs;
};

StructuredBuffer<GpuSectionDesc> gSections : register(t0);
Texture2D<float> gHiZ : register(t1);
RWStructuredBuffer<GpuTerrainDrawCmd> gSolidArgs : register(u0);
RWStructuredBuffer<GpuTerrainDrawCmd> gCutoutArgs : register(u1);
RWByteAddressBuffer gCounts : register(u2);
RWStructuredBuffer<GpuTerrainDrawCmd> gTranslucentArgs : register(u3);
RWStructuredBuffer<uint2> gTranslucentSortKeys : register(u4);

static const uint kSecValid = 1u;
static const uint kSecHasSolid = 2u;
static const uint kSecHasCutout = 4u;
static const uint kSecHasTranslucent = 8u;

uint floatToOrderedUint(float f) {
    uint u = asuint(f);
    uint mask = ((u & 0x80000000u) != 0u) ? 0xFFFFFFFFu : 0x80000000u;
    return u ^ mask;
}

static const uint kFlagHizValid = 1u;
static const uint kFlagFlipY = 2u;
static const uint kFlagBucketCull = 4u;
static const uint kFlagEnableHiZ = 8u;
static const uint kFlagReverseZ = 16u;

bool isOccludedHiZ(float3 bMin, float3 bMax, uint flags) {
    if ((flags & (kFlagHizValid | kFlagEnableHiZ))
        != (kFlagHizValid | kFlagEnableHiZ)) {
        return false;
    }
    if (hizMipCount == 0u || hizWidth <= 1.0 || hizHeight <= 1.0) {
        return false;
    }
    float3 corners[8];
    corners[0] = float3(bMin.x, bMin.y, bMin.z);
    corners[1] = float3(bMax.x, bMin.y, bMin.z);
    corners[2] = float3(bMin.x, bMax.y, bMin.z);
    corners[3] = float3(bMax.x, bMax.y, bMin.z);
    corners[4] = float3(bMin.x, bMin.y, bMax.z);
    corners[5] = float3(bMax.x, bMin.y, bMax.z);
    corners[6] = float3(bMin.x, bMax.y, bMax.z);
    corners[7] = float3(bMax.x, bMax.y, bMax.z);

    float minX = 1.0, maxX = -1.0;
    float minY = 1.0, maxY = -1.0;
    float minZ = 1.0;  // forward-Z: closest corner has smallest Z
    float maxZ = 0.0;  // reverse-Z: closest corner has largest Z
    float nearGuard = max(nearPlane, 0.05);

    [unroll]
    for (uint i = 0; i < 8; ++i) {
        float4 clip = mul(float4(corners[i], 1.0), viewProj);
        if (clip.w <= nearGuard) {
            return false;  // crosses near plane -> conservatively visible
        }
        float invW = 1.0 / clip.w;
        float ndcX = clip.x * invW;
        float ndcY = clip.y * invW;
        float ndcZ = clip.z * invW;
        minX = min(minX, ndcX);
        maxX = max(maxX, ndcX);
        minY = min(minY, ndcY);
        maxY = max(maxY, ndcY);
        minZ = min(minZ, ndcZ);
        maxZ = max(maxZ, ndcZ);
    }

    minX = clamp(minX, -1.0, 1.0);
    maxX = clamp(maxX, -1.0, 1.0);
    minY = clamp(minY, -1.0, 1.0);
    maxY = clamp(maxY, -1.0, 1.0);
    minZ = clamp(minZ, 0.0, 1.0);
    maxZ = clamp(maxZ, 0.0, 1.0);

    float u0 = minX * 0.5 + 0.5;
    float u1 = maxX * 0.5 + 0.5;
    float v0, v1;
    if ((flags & kFlagFlipY) != 0u) {
        v0 = minY * 0.5 + 0.5;
        v1 = maxY * 0.5 + 0.5;
    } else {
        v0 = 0.5 - maxY * 0.5;
        v1 = 0.5 - minY * 0.5;
    }

    float pxW = max((u1 - u0) * hizWidth, 1.0);
    float pxH = max((v1 - v0) * hizHeight, 1.0);
    int mip = clamp((int)ceil(log2(max(pxW, pxH))), 0, (int)hizMipCount - 1);

    int pw = max(1, (int)hizWidth);
    int ph = max(1, (int)hizHeight);
    int mw = max(1, pw >> mip);
    int mh = max(1, ph >> mip);
    // Match kHiZPass1Cs foldExtraBorder: texel x covers [x << mip, (x + 1) << mip), last extends to edge.
    int x0 = min((int)((uint)clamp((int)floor(u0 * hizWidth),  0, pw - 1) >> (uint)mip), mw - 1);
    int x1 = min((int)((uint)clamp((int)floor(u1 * hizWidth),  0, pw - 1) >> (uint)mip), mw - 1);
    int y0 = min((int)((uint)clamp((int)floor(v0 * hizHeight), 0, ph - 1) >> (uint)mip), mh - 1);
    int y1 = min((int)((uint)clamp((int)floor(v1 * hizHeight), 0, ph - 1) >> (uint)mip), mh - 1);

    float d00 = gHiZ.Load(int3(x0, y0, mip));
    float d10 = gHiZ.Load(int3(x1, y0, mip));
    float d01 = gHiZ.Load(int3(x0, y1, mip));
    float d11 = gHiZ.Load(int3(x1, y1, mip));

    if ((flags & kFlagReverseZ) != 0u) {
        float hizMin = min(min(d00, d10), min(d01, d11));
        return maxZ < (hizMin - 1e-5);
    }
    float hizMax = max(max(d00, d10), max(d01, d11));
    return minZ > (hizMax + 1e-5);
}

bool bucketVisible(uint b, float3 bMin, float3 bMax, bool enableCull) {
    if (!enableCull || b == 6u) return true;
    if (b == 0u) return bMin.x <= 0.01;
    if (b == 1u) return bMax.x >= -0.01;
    if (b == 2u) return bMin.y <= 0.01;
    if (b == 3u) return bMax.y >= -0.01;
    if (b == 4u) return bMin.z <= 0.01;
    if (b == 5u) return bMax.z >= -0.01;
    return true;
}

groupshared uint sSolidCount;
groupshared uint sSolidBase;
groupshared uint sCutoutCount;
groupshared uint sCutoutBase;
groupshared uint sTranslucentCount;
groupshared uint sTranslucentBase;

[numthreads(64, 1, 1)]
void main(uint3 dtid : SV_DispatchThreadID, uint gtid : SV_GroupIndex) {
    if (gtid == 0u) {
        sSolidCount = 0u;
        sCutoutCount = 0u;
        sTranslucentCount = 0u;
    }
    GroupMemoryBarrierWithGroupSync();

    uint idx = dtid.x;
    uint solidRunStart[7] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    uint solidRunQuads[7] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    uint solidRunCount = 0u;
    uint cutoutRunStart[7] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    uint cutoutRunQuads[7] = { 0u, 0u, 0u, 0u, 0u, 0u, 0u };
    uint cutoutRunCount = 0u;
    bool emitTranslucent = false;
    uint translucentStart = 0u;
    uint translucentQuads = 0u;
    uint translucentKey = 0u;

    if (idx < sectionCount) {
        GpuSectionDesc sec = gSections[idx];
        bool visible = (sec.flags & kSecValid) != 0u;
        float3 bMin = float3(0.0, 0.0, 0.0);
        float3 bMax = float3(0.0, 0.0, 0.0);

        if (visible) {
            float3 base = float3(sec.secX - camSecX, sec.secY - camSecY, sec.secZ - camSecZ) * 16.0
                - float3(camFracX, camFracY, camFracZ);
            bMin = base + float3(sec.localMinX, sec.localMinY, sec.localMinZ);
            bMax = base + float3(sec.localMaxX, sec.localMaxY, sec.localMaxZ);

            // 6-plane inward-facing frustum test
            [unroll]
            for (uint i = 0; i < 6; ++i) {
                float4 pl = frustumPlanes[i];
                float3 pv = float3(
                    pl.x >= 0.0 ? bMax.x : bMin.x,
                    pl.y >= 0.0 ? bMax.y : bMin.y,
                    pl.z >= 0.0 ? bMax.z : bMin.z
                );
                if (dot(pl.xyz, pv) + pl.w < 0.0) {
                    visible = false;
                }
            }
        }

        uint flags = asuint(flagsRaw);
        if (visible && isOccludedHiZ(bMin, bMax, flags)) {
            visible = false;
        }

        if (visible) {
#ifndef TRANSLUCENT_ONLY
            bool doBucketCull = (flags & kFlagBucketCull) != 0u;

            if ((sec.flags & kSecHasSolid) != 0u && sec.solidBucketMask != 0u) {
                bool hasRun = false;
                uint runStartVert = 0u;
                uint runQuads = 0u;
                [unroll]
                for (uint b = 0; b < 7; ++b) {
                    if ((sec.solidBucketMask & (1u << b)) == 0u) continue;
                    uint qCount = sec.solidBucketQuadCount[b];
                    if (qCount == 0u) continue;
                    if (!bucketVisible(b, bMin, bMax, doBucketCull)) continue;

                    uint vStart = sec.solidBucketVertexStart[b];
                    if (hasRun && (runStartVert + runQuads * 4u) == vStart) {
                        runQuads += qCount;
                    } else {
                        if (hasRun && solidRunCount < 7u) {
                            solidRunStart[solidRunCount] = runStartVert;
                            solidRunQuads[solidRunCount] = runQuads;
                            ++solidRunCount;
                        }
                        hasRun = true;
                        runStartVert = vStart;
                        runQuads = qCount;
                    }
                }
                if (hasRun && solidRunCount < 7u) {
                    solidRunStart[solidRunCount] = runStartVert;
                    solidRunQuads[solidRunCount] = runQuads;
                    ++solidRunCount;
                }
            }

            if ((sec.flags & kSecHasCutout) != 0u && sec.cutoutBucketMask != 0u) {
                bool hasRun = false;
                uint runStartVert = 0u;
                uint runQuads = 0u;
                [unroll]
                for (uint b = 0; b < 7; ++b) {
                    if ((sec.cutoutBucketMask & (1u << b)) == 0u) continue;
                    uint qCount = sec.cutoutBucketQuadCount[b];
                    if (qCount == 0u) continue;
                    if (!bucketVisible(b, bMin, bMax, doBucketCull)) continue;

                    uint vStart = sec.cutoutBucketVertexStart[b];
                    if (hasRun && (runStartVert + runQuads * 4u) == vStart) {
                        runQuads += qCount;
                    } else {
                        if (hasRun && cutoutRunCount < 7u) {
                            cutoutRunStart[cutoutRunCount] = runStartVert;
                            cutoutRunQuads[cutoutRunCount] = runQuads;
                            ++cutoutRunCount;
                        }
                        hasRun = true;
                        runStartVert = vStart;
                        runQuads = qCount;
                    }
                }
                if (hasRun && cutoutRunCount < 7u) {
                    cutoutRunStart[cutoutRunCount] = runStartVert;
                    cutoutRunQuads[cutoutRunCount] = runQuads;
                    ++cutoutRunCount;
                }
            }
#endif
            if ((sec.flags & kSecHasTranslucent) != 0u && sec.translucentQuadCount > 0u) {
                emitTranslucent = true;
                translucentStart = sec.translucentVertexStart;
                translucentQuads = sec.translucentQuadCount;
                float3 center = 0.5 * (bMin + bMax);
                float distSq = dot(center, center);
                // Invert ordered uint so ascending bitonic sort yields back-to-front order.
                translucentKey = ~floatToOrderedUint(distSq);
            }
        }
    }

    uint localSolidBase = 0u;
    uint localCutoutBase = 0u;
#ifndef TRANSLUCENT_ONLY
    if (solidRunCount > 0u) {
        InterlockedAdd(sSolidCount, solidRunCount, localSolidBase);
    }
    if (cutoutRunCount > 0u) {
        InterlockedAdd(sCutoutCount, cutoutRunCount, localCutoutBase);
    }
#endif
    uint localTranslucentBase = 0u;
    if (emitTranslucent) {
        InterlockedAdd(sTranslucentCount, 1u, localTranslucentBase);
    }
    GroupMemoryBarrierWithGroupSync();

    if (gtid == 0u) {
        sSolidBase = maxSolidArgs;
        sCutoutBase = maxCutoutArgs;
        sTranslucentBase = maxTranslucentArgs;
#ifndef TRANSLUCENT_ONLY
        if (sSolidCount > 0u && gCounts.Load(0) < maxSolidArgs) {
            gCounts.InterlockedAdd(0, sSolidCount, sSolidBase);
        }
        if (sCutoutCount > 0u && gCounts.Load(4) < maxCutoutArgs) {
            gCounts.InterlockedAdd(4, sCutoutCount, sCutoutBase);
        }
#endif
        if (sTranslucentCount > 0u && gCounts.Load(8) < maxTranslucentArgs) {
            gCounts.InterlockedAdd(8, sTranslucentCount, sTranslucentBase);
        }
    }
    GroupMemoryBarrierWithGroupSync();

#ifndef TRANSLUCENT_ONLY
    for (uint s = 0u; s < solidRunCount; ++s) {
        uint dst = sSolidBase + localSolidBase + s;
        if (dst < maxSolidArgs) {
            GpuTerrainDrawCmd cmd;
            cmd.sectionIdx = idx;
            cmd.indexCountPerInstance = solidRunQuads[s] * 6u;
            cmd.instanceCount = 1u;
            cmd.startIndexLocation = 0u;
            cmd.baseVertexLocation = (int)solidRunStart[s];
            cmd.startInstanceLocation = 0u;
            gSolidArgs[dst] = cmd;
        }
    }
    for (uint c = 0u; c < cutoutRunCount; ++c) {
        uint dst = sCutoutBase + localCutoutBase + c;
        if (dst < maxCutoutArgs) {
            GpuTerrainDrawCmd cmd;
            cmd.sectionIdx = idx;
            cmd.indexCountPerInstance = cutoutRunQuads[c] * 6u;
            cmd.instanceCount = 1u;
            cmd.startIndexLocation = 0u;
            cmd.baseVertexLocation = (int)cutoutRunStart[c];
            cmd.startInstanceLocation = 0u;
            gCutoutArgs[dst] = cmd;
        }
    }
#endif
    if (emitTranslucent) {
        uint dst = sTranslucentBase + localTranslucentBase;
        if (dst < maxTranslucentArgs) {
            GpuTerrainDrawCmd cmd;
            cmd.sectionIdx = idx;
            cmd.indexCountPerInstance = translucentQuads * 6u;
            cmd.instanceCount = 1u;
            cmd.startIndexLocation = 0u;
            cmd.baseVertexLocation = (int)translucentStart;
            cmd.startInstanceLocation = 0u;
            gTranslucentArgs[dst] = cmd;
            gTranslucentSortKeys[dst] = uint2(translucentKey, dst);
        }
    }
}
)";

// Single-dispatch LDS bitonic sort + scatter for up to 2048 translucent sections.
// Any sections beyond 2048 are copied unsorted at the tail as a safety net.
static const char* kTranslucentSortCs = R"(
struct GpuTerrainDrawCmd {
    uint sectionIdx;
    uint indexCountPerInstance;
    uint instanceCount;
    uint startIndexLocation;
    int baseVertexLocation;
    uint startInstanceLocation;
};

cbuffer SortCB : register(b1) {
    uint maxTranslucentArgs;
    uint sortK;
    uint sortJ;
    uint sortN;
};

StructuredBuffer<GpuTerrainDrawCmd> gRawArgs : register(t0);
ByteAddressBuffer gCounts : register(t1);
RWStructuredBuffer<GpuTerrainDrawCmd> gSortedArgs : register(u0);
RWStructuredBuffer<uint2> gSortKeys : register(u1);

static const uint kSortN = 2048u;
static const uint kThreads = 512u;
groupshared uint2 sKeys[kSortN];

[numthreads(512, 1, 1)]
void main(uint3 gtid : SV_GroupThreadID) {
    uint tid = gtid.x;
    uint count = min(gCounts.Load(8), maxTranslucentArgs);
    if (count == 0u) return;

    uint sortCount = min(count, kSortN);

    [unroll]
    for (uint i = 0u; i < 4u; ++i) {
        uint idx = tid + i * kThreads;
        sKeys[idx] = (idx < sortCount) ? gSortKeys[idx] : uint2(0xFFFFFFFFu, 0xFFFFFFFFu);
    }
    GroupMemoryBarrierWithGroupSync();

    // Ascending bitonic sort on ~floatToOrderedUint(distSq) => back-to-front order.
    for (uint k = 2u; k <= kSortN; k <<= 1u) {
        for (uint j = k >> 1u; j > 0u; j >>= 1u) {
            uint lowMask = j - 1u;
            [unroll]
            for (uint pOff = 0u; pOff < 1024u; pOff += kThreads) {
                uint p = tid + pOff;
                uint block = p & ~lowMask;
                uint a = (block << 1u) | (p & lowMask);
                uint b = a | j;
                bool ascending = ((a & k) == 0u);
                uint2 ka = sKeys[a];
                uint2 kb = sKeys[b];
                bool swapIt = ascending ? (ka.x > kb.x) : (ka.x < kb.x);
                if (swapIt) {
                    sKeys[a] = kb;
                    sKeys[b] = ka;
                }
            }
            GroupMemoryBarrierWithGroupSync();
        }
    }

    [unroll]
    for (uint o = 0u; o < 4u; ++o) {
        uint idx = tid + o * kThreads;
        if (idx < sortCount) {
            uint srcIdx = sKeys[idx].y;
            if (srcIdx < maxTranslucentArgs) {
                gSortedArgs[idx] = gRawArgs[srcIdx];
            }
        }
    }

    for (uint tail = kSortN + tid; tail < count; tail += kThreads) {
        gSortedArgs[tail] = gRawArgs[tail];
    }
}
)";

// Multi-pass global bitonic sort shaders for >2048 translucent sections.
// Shares the exact same root signature as kTranslucentSortCs:
//   b0: (maxTranslucentArgs, sortK, sortJ, sortN)
//   t0: gRawArgs, t1: gCounts, u0: gSortedArgs, u1: gSortKeys
// Pass 1 (Init): sorts each 2048-element block in LDS with global direction bit
// ((groupBase + localA) & k) == 0 and pads [count..sortN-1] with 0xFFFFFFFF.
static const char* kTranslucentSortInitCs = R"(
cbuffer SortCB : register(b1) {
    uint maxTranslucentArgs;
    uint sortK;
    uint sortJ;
    uint sortN;
};

ByteAddressBuffer gCounts : register(t1);
RWStructuredBuffer<uint2> gSortKeys : register(u1);

static const uint kSortN = 2048u;
static const uint kThreads = 512u;
groupshared uint2 sKeys[kSortN];

[numthreads(512, 1, 1)]
void main(uint3 gid : SV_GroupID, uint3 gtid : SV_GroupThreadID) {
    uint tid = gtid.x;
    uint groupBase = gid.x * kSortN;
    if (groupBase >= sortN) return;

    uint count = min(gCounts.Load(8), maxTranslucentArgs);
    if (count == 0u) return;

    // Padding-only blocks are already sorted; fill sentinel keys without LDS/barriers.
    if (groupBase >= count) {
        [unroll]
        for (uint p = 0u; p < 4u; ++p) {
            uint gIdx = groupBase + tid + p * kThreads;
            if (gIdx < sortN) {
                gSortKeys[gIdx] = uint2(0xFFFFFFFFu, 0xFFFFFFFFu);
            }
        }
        return;
    }

    [unroll]
    for (uint i = 0u; i < 4u; ++i) {
        uint localIdx = tid + i * kThreads;
        uint gIdx = groupBase + localIdx;
        sKeys[localIdx] = (gIdx < count) ? gSortKeys[gIdx] : uint2(0xFFFFFFFFu, 0xFFFFFFFFu);
    }
    GroupMemoryBarrierWithGroupSync();

    for (uint k = 2u; k <= kSortN; k <<= 1u) {
        for (uint j = k >> 1u; j > 0u; j >>= 1u) {
            uint lowMask = j - 1u;
            [unroll]
            for (uint pOff = 0u; pOff < 1024u; pOff += kThreads) {
                uint p = tid + pOff;
                uint block = p & ~lowMask;
                uint a = (block << 1u) | (p & lowMask);
                uint b = a | j;
                bool ascending = (((groupBase + a) & k) == 0u);
                uint2 ka = sKeys[a];
                uint2 kb = sKeys[b];
                bool swapIt = ascending ? (ka.x > kb.x) : (ka.x < kb.x);
                if (swapIt) {
                    sKeys[a] = kb;
                    sKeys[b] = ka;
                }
            }
            GroupMemoryBarrierWithGroupSync();
        }
    }

    [unroll]
    for (uint o = 0u; o < 4u; ++o) {
        uint localIdx = tid + o * kThreads;
        uint gIdx = groupBase + localIdx;
        if (gIdx < sortN) {
            gSortKeys[gIdx] = sKeys[localIdx];
        }
    }
}
)";

// Pass 2 (Step): global compare-and-swap for stride sortJ >= 2048.
static const char* kTranslucentSortStepCs = R"(
cbuffer SortCB : register(b1) {
    uint maxTranslucentArgs;
    uint sortK;
    uint sortJ;
    uint sortN;
};

ByteAddressBuffer gCounts : register(t1);
RWStructuredBuffer<uint2> gSortKeys : register(u1);

[numthreads(256, 1, 1)]
void main(uint3 dtid : SV_DispatchThreadID) {
    uint p = dtid.x;
    if (p >= (sortN >> 1u)) return;

    uint count = min(gCounts.Load(8), maxTranslucentArgs);
    if (count == 0u) return;

    uint lowMask = sortJ - 1u;
    uint block = p & ~lowMask;
    uint a = (block << 1u) | (p & lowMask);
    uint b = a | sortJ;
    if (b >= sortN) return;

    bool ascending = ((a & sortK) == 0u);
    uint2 ka = gSortKeys[a];
    uint2 kb = gSortKeys[b];
    bool swapIt = ascending ? (ka.x > kb.x) : (ka.x < kb.x);
    if (swapIt) {
        gSortKeys[a] = kb;
        gSortKeys[b] = ka;
    }
}
)";

// Pass 3 (LocalMerge): fused LDS bitonic merge for j = 1024..1 within each 2048-element block.
static const char* kTranslucentSortLocalMergeCs = R"(
cbuffer SortCB : register(b1) {
    uint maxTranslucentArgs;
    uint sortK;
    uint sortJ;
    uint sortN;
};

ByteAddressBuffer gCounts : register(t1);
RWStructuredBuffer<uint2> gSortKeys : register(u1);

static const uint kSortN = 2048u;
static const uint kThreads = 512u;
groupshared uint2 sKeys[kSortN];

[numthreads(512, 1, 1)]
void main(uint3 gid : SV_GroupID, uint3 gtid : SV_GroupThreadID) {
    uint tid = gtid.x;
    uint groupBase = gid.x * kSortN;
    if (groupBase >= sortN) return;

    uint count = min(gCounts.Load(8), maxTranslucentArgs);
    if (count == 0u) return;

    // sortK >= 4096 => direction is uniform across the entire 2048-element group.
    bool ascending = ((groupBase & sortK) == 0u);

    [unroll]
    for (uint i = 0u; i < 4u; ++i) {
        uint localIdx = tid + i * kThreads;
        uint gIdx = groupBase + localIdx;
        sKeys[localIdx] = (gIdx < sortN) ? gSortKeys[gIdx] : uint2(0xFFFFFFFFu, 0xFFFFFFFFu);
    }
    GroupMemoryBarrierWithGroupSync();

    for (uint j = 1024u; j > 0u; j >>= 1u) {
        uint lowMask = j - 1u;
        [unroll]
        for (uint pOff = 0u; pOff < 1024u; pOff += kThreads) {
            uint p = tid + pOff;
            uint block = p & ~lowMask;
            uint a = (block << 1u) | (p & lowMask);
            uint b = a | j;
            uint2 ka = sKeys[a];
            uint2 kb = sKeys[b];
            bool swapIt = ascending ? (ka.x > kb.x) : (ka.x < kb.x);
            if (swapIt) {
                sKeys[a] = kb;
                sKeys[b] = ka;
            }
        }
        GroupMemoryBarrierWithGroupSync();
    }

    [unroll]
    for (uint o = 0u; o < 4u; ++o) {
        uint localIdx = tid + o * kThreads;
        uint gIdx = groupBase + localIdx;
        if (gIdx < sortN) {
            gSortKeys[gIdx] = sKeys[localIdx];
        }
    }
}
)";

// Pass 4 (Scatter): gather sorted draw commands into gSortedArgs.
static const char* kTranslucentSortScatterCs = R"(
struct GpuTerrainDrawCmd {
    uint sectionIdx;
    uint indexCountPerInstance;
    uint instanceCount;
    uint startIndexLocation;
    int baseVertexLocation;
    uint startInstanceLocation;
};

cbuffer SortCB : register(b1) {
    uint maxTranslucentArgs;
    uint sortK;
    uint sortJ;
    uint sortN;
};

StructuredBuffer<GpuTerrainDrawCmd> gRawArgs : register(t0);
ByteAddressBuffer gCounts : register(t1);
RWStructuredBuffer<GpuTerrainDrawCmd> gSortedArgs : register(u0);
RWStructuredBuffer<uint2> gSortKeys : register(u1);

[numthreads(256, 1, 1)]
void main(uint3 dtid : SV_DispatchThreadID) {
    uint idx = dtid.x;
    uint count = min(gCounts.Load(8), maxTranslucentArgs);
    if (idx >= count) return;

    if (idx < sortN) {
        uint srcIdx = gSortKeys[idx].y;
        if (srcIdx < maxTranslucentArgs) {
            gSortedArgs[idx] = gRawArgs[srcIdx];
        }
    } else {
        gSortedArgs[idx] = gRawArgs[idx];
    }
}
)";

// Common VS/PS definitions shared by 16B and 20B vertex modes.
static const char* kTerrainVsHeader = R"(
struct GpuSectionDesc {
    int secX;
    int secY;
    int secZ;
    uint flags;
    float localMinX;
    float localMinY;
    float localMinZ;
    uint solidBucketMask;
    float localMaxX;
    float localMaxY;
    float localMaxZ;
    uint cutoutBucketMask;
    uint solidBucketVertexStart[7];
    uint solidBucketQuadCount[7];
    uint cutoutBucketVertexStart[7];
    uint cutoutBucketQuadCount[7];
    uint translucentVertexStart;
    uint translucentQuadCount;
    uint _tPad0;
    uint _tPad1;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 frustumPlanes[6];
    int camSecX;
    int camSecY;
    int camSecZ;
    float camFracX;
    float camFracY;
    float camFracZ;
    float nearPlane;
    float farPlane;
    float hizWidth;
    float hizHeight;
    float invHizWidth;
    float invHizHeight;
    uint hizMipCount;
    uint sectionCount;
    uint maxSolidArgs;
    uint maxCutoutArgs;
    float4 fogColor;
    float fogStart;
    float fogEnd;
    float alphaCutoff;
    float flagsRaw;
};

cbuffer DrawConst : register(b1) {
    uint sectionIdx;
};

StructuredBuffer<GpuSectionDesc> gSections : register(t0);

struct VSOut {
    float4 pos : SV_POSITION;
    float4 color : COLOR0;
    float2 uv0 : TEXCOORD0;
    float2 uv2 : TEXCOORD1;
    float fogFactor : TEXCOORD2;
    nointerpolation float fadeFactor : TEXCOORD3;
};

float4 unpackColor(uint c) {
    return float4(
        (c & 0xFFu) * (1.0 / 255.0),
        ((c >> 8) & 0xFFu) * (1.0 / 255.0),
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}
)";

static const char* kTerrainVs16 = R"(
VSOut main(uint4 raw : POSITION) {
    VSOut o;
    GpuSectionDesc sec = gSections[sectionIdx];
    uint px = raw.x & 0xFFFFu;
    uint py = (raw.x >> 16) & 0xFFFFu;
    uint pz = raw.y & 0xFFFFu;
    uint light = (raw.y >> 16) & 0xFFFFu;

    float3 localPos = float3(px, py, pz) * (1.0 / 1024.0) - 16.0;
    float3 relPos = float3(sec.secX - camSecX, sec.secY - camSecY, sec.secZ - camSecZ) * 16.0
        - float3(camFracX, camFracY, camFracZ) + localPos;

    uint flags = asuint(flagsRaw);
    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    if ((flags & 2u) != 0u) {
        clipPos.y = -clipPos.y;
    }
    o.pos = clipPos;
    o.color = unpackColor(raw.z);
    o.uv0 = float2(raw.w & 0xFFFFu, (raw.w >> 16) & 0xFFFFu) * (1.0 / 65535.0);
    float2 lm = float2(light & 0xFFu, (light >> 8) & 0xFFu);
    o.uv2 = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    float viewDist = length(relPos);
    o.fogFactor = (fogEnd > fogStart && fogColor.a > 0.0)
        ? saturate((viewDist - fogStart) / (fogEnd - fogStart)) * fogColor.a
        : 0.0;
    o.fadeFactor = ((flags & 64u) != 0u) ? saturate(asfloat(sec._tPad0)) : 1.0;
    return o;
}
)";

static const char* kTerrainVs20 = R"(
VSOut main(uint3 raw0 : TEXCOORD0, float2 uv : TEXCOORD1) {
    VSOut o;
    GpuSectionDesc sec = gSections[sectionIdx];
    uint px = raw0.x & 0xFFFFu;
    uint py = (raw0.x >> 16) & 0xFFFFu;
    uint pz = raw0.y & 0xFFFFu;
    uint light = (raw0.y >> 16) & 0xFFFFu;

    float3 localPos = float3(px, py, pz) * (1.0 / 1024.0) - 16.0;
    float3 relPos = float3(sec.secX - camSecX, sec.secY - camSecY, sec.secZ - camSecZ) * 16.0
        - float3(camFracX, camFracY, camFracZ) + localPos;

    uint flags = asuint(flagsRaw);
    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    if ((flags & 2u) != 0u) {
        clipPos.y = -clipPos.y;
    }
    o.pos = clipPos;
    o.color = unpackColor(raw0.z);
    o.uv0 = uv;
    float2 lm = float2(light & 0xFFu, (light >> 8) & 0xFFu);
    o.uv2 = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    float viewDist = length(relPos);
    o.fogFactor = (fogEnd > fogStart && fogColor.a > 0.0)
        ? saturate((viewDist - fogStart) / (fogEnd - fogStart)) * fogColor.a
        : 0.0;
    o.fadeFactor = ((flags & 64u) != 0u) ? saturate(asfloat(sec._tPad0)) : 1.0;
    return o;
}
)";

static const char* kTerrainPsBody = R"(
cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 frustumPlanes[6];
    int camSecX;
    int camSecY;
    int camSecZ;
    float camFracX;
    float camFracY;
    float camFracZ;
    float nearPlane;
    float farPlane;
    float hizWidth;
    float hizHeight;
    float invHizWidth;
    float invHizHeight;
    uint hizMipCount;
    uint sectionCount;
    uint maxSolidArgs;
    uint maxCutoutArgs;
    float4 fogColor;
    float fogStart;
    float fogEnd;
    float alphaCutoff;
    float flagsRaw;
};

Texture2D gAtlas : register(t1);
Texture2D gLightmap : register(t2);
SamplerState gAtlasSampler : register(s3);
SamplerState gLightmapSampler : register(s1);

struct VSOut {
    float4 pos : SV_POSITION;
    float4 color : COLOR0;
    float2 uv0 : TEXCOORD0;
    float2 uv2 : TEXCOORD1;
    float fogFactor : TEXCOORD2;
    nointerpolation float fadeFactor : TEXCOORD3;
};

float4 sampleNearest(Texture2D source, SamplerState samp, float2 uv) {
    float2 texSize;
    source.GetDimensions(texSize.x, texSize.y);
    float2 pixelSize = 1.0 / max(texSize, float2(1.0, 1.0));
    float2 du = ddx(uv);
    float2 dv = ddy(uv);
    float2 invTexelScreenSize = rsqrt(max(du * du + dv * dv, float2(1e-16, 1e-16)));
    float2 uvTexelCoords = uv * texSize;
    float2 texelCenter = floor(uvTexelCoords + 0.5) - 0.5;
    float2 texelOffset = uvTexelCoords - texelCenter;
    texelOffset = saturate((texelOffset - 0.5) * (pixelSize * invTexelScreenSize) + 0.5);
    float2 snappedUv = (texelCenter + texelOffset) * pixelSize;
    return source.SampleGrad(samp, snappedUv, du, dv);
}

// Opt-in 4-tap rotated-grid supersampling (VulkanMod pattern) with Polydium
// zero-blend early-out back to sampleNearest().
float4 sampleRGSS(Texture2D source, SamplerState samp, float2 uv) {
    float2 texSize;
    source.GetDimensions(texSize.x, texSize.y);
    float2 du = ddx(uv);
    float2 dv = ddy(uv);
    float2 dTexU = du * texSize;
    float2 dTexV = dv * texSize;
    float maxDer = max(dot(dTexU, dTexU), dot(dTexV, dTexV));
    float mipLevel = 0.5 * log2(max(maxDer, 1e-8));
    float blendFactor = saturate(mipLevel);
    if (blendFactor == 0.0) {
        return sampleNearest(source, samp, uv);
    }

    static const float2 kRgssOffsets[4] = {
        float2( 0.125,  0.375),
        float2(-0.125, -0.375),
        float2( 0.375, -0.125),
        float2(-0.375,  0.125)
    };
    float4 rgss = float4(0.0, 0.0, 0.0, 0.0);
    [unroll]
    for (uint t = 0u; t < 4u; ++t) {
        float2 sampleUv = uv + kRgssOffsets[t].x * du + kRgssOffsets[t].y * dv;
        rgss += source.SampleGrad(samp, sampleUv, du, dv);
    }
    rgss *= 0.25;
    if (blendFactor >= 1.0) {
        return rgss;
    }
    float4 nearest = sampleNearest(source, samp, uv);
    return lerp(nearest, rgss, blendFactor);
}

#ifndef CUTOUT_PASS
[earlydepthstencil]
#endif
float4 main(VSOut i) : SV_TARGET {
    uint flags = asuint(flagsRaw);
    float4 tex = ((flags & 32u) != 0u)
        ? sampleRGSS(gAtlas, gAtlasSampler, i.uv0)
        : sampleNearest(gAtlas, gAtlasSampler, i.uv0);
#ifdef CUTOUT_PASS
    if ((tex.a * i.color.a) < alphaCutoff) discard;
#endif
    float4 lm = gLightmap.Sample(gLightmapSampler, i.uv2);
    float4 col = tex * i.color * lm;
    if ((flags & 64u) != 0u && i.fadeFactor < 1.0) {
        col.rgb = lerp(fogColor.rgb, col.rgb, saturate(i.fadeFactor));
    }
    if (i.fogFactor > 0.0) {
        col.rgb = lerp(col.rgb, fogColor.rgb, i.fogFactor);
    }
    return col;
}
)";

// ---------------------------------------------------------------------------
// Internal State
// ---------------------------------------------------------------------------

struct FreeBlock {
    int offset = 0;
    int count = 0;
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

struct State {
    std::mutex mutex;
    // Leaf mutex protecting CPU allocator, section tracking, and staging ring
    // so background upload threads never block on GPU command list recording.
    std::mutex uploadMutex;
    std::atomic<bool> ready{ false };
    bool use20ByteVerts = false;
    uint32_t vertexStride = 16;
    int maxVertices = kDefaultMaxVertices;
    int maxSections = kDefaultMaxSections;
    uint32_t maxSolidArgs = 0;
    uint32_t maxCutoutArgs = 0;
    uint32_t maxTranslucentArgs = 0;
    uint32_t sortKeyCapacity = 0;
    int flushedTranslucentSections = 0;  // protected by mutex; tracks last flushed GPU section count
    bool countsZeroed = false;           // protected by mutex; true when countBuffer is known zero
    std::string lastError;

    // Allocator state (protected by uploadMutex; active counts atomic for lock-free reads)
    std::vector<FreeBlock> freeList;
    std::vector<DeferredFree> deferredFrees;
    int usedVertices = 0;
    std::vector<uint8_t> sectionValid;
    std::vector<uint8_t> sectionHasTranslucent;
    std::atomic<int> activeSections{ 0 };
    std::atomic<int> activeTranslucentSections{ 0 };

    // Persistent GPU resources
    bool sharedTerrain = false;
    bool univRootSigActive = false;
    bool useBindlessHeap = false;
    ComPtr<ID3D12Resource> vertexArena;
    ComPtr<ID3D12Resource> indexBuffer;
    ComPtr<ID3D12Resource> indexInitStaging;
    bool indexBufReady = false;
    ComPtr<ID3D12Resource> sectionBuffer;
    ComPtr<ID3D12Resource> solidArgBuffer;
    ComPtr<ID3D12Resource> cutoutArgBuffer;
    ComPtr<ID3D12Resource> translucentArgBuffer;
    ComPtr<ID3D12Resource> translucentSortedArgBuffer;
    ComPtr<ID3D12Resource> translucentSortKeys;
    ComPtr<ID3D12Resource> countBuffer;
    ComPtr<ID3D12Resource> frameUniformBuf[kFrameSlots];
    uint8_t* frameUniformPtr[kFrameSlots] = {};
    UINT frameUniformCursor[kFrameSlots] = {};
    UINT frameUniformActiveOffset[kFrameSlots] = {};
    // Track last uploaded frame uniforms for Hi-Z invalidation
    float lastFrameViewProj[16] = {};
    int32_t lastFrameCamSecX = 0;
    int32_t lastFrameCamSecY = 0;
    int32_t lastFrameCamSecZ = 0;
    float lastFrameCamFracX = 0.0f;
    float lastFrameCamFracY = 0.0f;
    float lastFrameCamFracZ = 0.0f;
    bool hasLastFrameCamera = false;
    uint32_t lastFrameFlags = 0;

    // Tracked states for our internal DEFAULT buffers (reset on new command list)
    CommandContext* lastCmdCtx = nullptr;
    uint64_t lastCmdFence = UINT64_MAX;
    UINT lastCmdSlot = UINT_MAX;
    D3D12_RESOURCE_STATES vertexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES indexState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES sectionState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES solidArgState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES cutoutArgState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES translucentArgState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES translucentSortedArgState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES translucentSortKeysState = D3D12_RESOURCE_STATE_COMMON;
    D3D12_RESOURCE_STATES countState = D3D12_RESOURCE_STATE_COMMON;

    // Upload staging ring (4 slots (kFrameSlots), protected by uploadMutex)
    ComPtr<ID3D12Resource> stagingRing[kFrameSlots];
    uint8_t* stagingPtr[kFrameSlots] = {};
    uint64_t stagingCursor[kFrameSlots] = {};
    uint64_t slotPendingFence[kFrameSlots] = {};
    uint64_t slotCopyFence[kFrameSlots] = {};
    std::vector<OverflowBuf> overflow[kFrameSlots];
    std::vector<OverflowBuf> overflowPool;
    uint64_t overflowPoolBytes = 0;
    UINT activeUploadSlot = 0;
    std::vector<PendingCopy> pendingCopies;

    // Dedicated CPU-only descriptor heap for ClearUnorderedAccessViewUint
    ComPtr<ID3D12DescriptorHeap> cpuUavHeap;   // CPU-only for ClearUnorderedAccessViewUint

    // Hi-Z pyramid
    ComPtr<ID3D12Resource> hizTex;
    int hizWidth = 0;
    int hizHeight = 0;
    UINT hizMipCount = 0;
    bool hizValid = false;
    uint32_t hizLastReverseZ = UINT32_MAX;
    uint64_t geometryRevision = 0;
    uint64_t hizBuiltGeometryRevision = UINT64_MAX;
    ID3D12Resource* hizLastDepthRes = nullptr;
    float hizLastViewProj[16] = {};
    int32_t hizLastCamSecX = 0;
    int32_t hizLastCamSecY = 0;
    int32_t hizLastCamSecZ = 0;
    float hizLastCamFracX = 0.0f;
    float hizLastCamFracY = 0.0f;
    float hizLastCamFracZ = 0.0f;

    // Pipelines & signatures (all PSOs share dx12_scene's universal root signature)
    ComPtr<ID3D12RootSignature> univRootSig;
    ComPtr<ID3D12PipelineState> hizPass1Pso;
    ComPtr<ID3D12PipelineState> hizPass2Pso;
    ComPtr<ID3D12PipelineState> hizDownsamplePso;

    ComPtr<ID3D12PipelineState> cullPso;
    ComPtr<ID3D12PipelineState> cullTranslucentOnlyPso;

    ComPtr<ID3D12PipelineState> translucentSortPso;
    ComPtr<ID3D12PipelineState> translucentSortInitPso;
    ComPtr<ID3D12PipelineState> translucentSortStepPso;
    ComPtr<ID3D12PipelineState> translucentSortLocalMergePso;
    ComPtr<ID3D12PipelineState> translucentSortScatterPso;

    ComPtr<ID3D12CommandSignature> cmdSig;
    // [pass: 0=solid, 1=cutout, 2=translucent][hasDepth: 0/1][reverseZ: 0/1][flipY: 0/1]
    ComPtr<ID3D12PipelineState> gfxPso[3][2][2][2];

    // SM 6.5 Amplification + Mesh Shader fast path state
    bool meshShaderEnvDisabled = false;
    bool meshShaderUserEnabled = true;
    bool meshShaderInitOk = false;
    uint32_t lastSectionCount = 0;

    // Descriptor caches & per-slot transient table bump cursor
    struct MeshPassDescCache {
        ID3D12Resource* secRes = nullptr;
        ID3D12Resource* vertRes = nullptr;
        ID3D12Resource* hizRes = nullptr;
        UINT hizMips = 0;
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
    ID3D12Resource* hizCachedDepthRes[kFrameSlots] = {};
    DXGI_FORMAT hizCachedDepthFmt[kFrameSlots] = {};
    bool cullStaticDescValid[kFrameSlots] = {};
    ID3D12Resource* cullCachedHizRes[kFrameSlots] = {};
    UINT transientTableCursor[kFrameSlots] = {};
    MeshPassDescCache meshPassCache[kFrameSlots][kMaxTransientPassTables] = {};
};

static State gState;

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

void setErr(const std::string& msg) {
    gState.lastError = msg;
    dbgLog("[gpu_terrain] %s", msg.c_str());
}

uint64_t alignUp(uint64_t v, uint64_t a) {
    return (v + (a - 1)) & ~(a - 1);
}

uint32_t nextPow2(uint32_t v) {
    if (v <= 1u) return 1u;
    --v;
    v |= v >> 1;
    v |= v >> 2;
    v |= v >> 4;
    v |= v >> 8;
    v |= v >> 16;
    return v + 1u;
}

ComPtr<ID3D12Resource> createBufferRes(ID3D12Device* dev, D3D12_HEAP_TYPE heapType,
    uint64_t sizeBytes, D3D12_RESOURCE_FLAGS flags, D3D12_RESOURCE_STATES initState,
    const char* name) {
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = heapType;
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER;
    rd.Width = sizeBytes;
    rd.Height = 1;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = DXGI_FORMAT_UNKNOWN;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    rd.Flags = flags;
    ComPtr<ID3D12Resource> res;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            initState, nullptr, IID_PPV_ARGS(&res)))) {
        setErr(std::string("CreateCommittedResource failed: ") + name);
        return nullptr;
    }
    return res;
}

ComPtr<ID3DBlob> compileShader(const char* src, const char* target,
    const D3D_SHADER_MACRO* defines, const char* label) {
    ComPtr<ID3DBlob> blob;
    ComPtr<ID3DBlob> errBlob;
    UINT flags = D3DCOMPILE_OPTIMIZATION_LEVEL3;
    HRESULT hr = psocache::compileShaderCached(src, std::strlen(src), label, defines, nullptr,
        "main", target, flags, 0, &blob, &errBlob);
    if (FAILED(hr)) {
        std::string msg = std::string("D3DCompile failed (") + label + "): ";
        if (errBlob && errBlob->GetBufferPointer()) {
            msg.append(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        setErr(msg);
        return nullptr;
    }
    return blob;
}

void syncCommandListGeneration(CommandContext* ctx) {
    if (!ctx) return;
    if (gState.lastCmdCtx != ctx ||
        gState.lastCmdFence != ctx->fenceValue ||
        gState.lastCmdSlot != ctx->currentListSlot) {
        gState.lastCmdCtx = ctx;
        gState.lastCmdFence = ctx->fenceValue;
        gState.lastCmdSlot = ctx->currentListSlot;
        gState.vertexState = D3D12_RESOURCE_STATE_COMMON;
        gState.indexState = D3D12_RESOURCE_STATE_COMMON;
        gState.sectionState = D3D12_RESOURCE_STATE_COMMON;
        gState.solidArgState = D3D12_RESOURCE_STATE_COMMON;
        gState.cutoutArgState = D3D12_RESOURCE_STATE_COMMON;
        gState.translucentArgState = D3D12_RESOURCE_STATE_COMMON;
        gState.translucentSortedArgState = D3D12_RESOURCE_STATE_COMMON;
        gState.translucentSortKeysState = D3D12_RESOURCE_STATE_COMMON;
        gState.countState = D3D12_RESOURCE_STATE_COMMON;
        UINT slot = ctx->currentListSlot % kFrameSlots;
        gState.frameUniformCursor[slot] = 0;
        gState.frameUniformActiveOffset[slot] = 0;
        gState.transientTableCursor[slot] = 0;
    }
}

void transitionBuf(ID3D12GraphicsCommandList* list, ID3D12Resource* res,
    D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
    if (!res || cur == dst) return;
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = cur;
    b.Transition.StateAfter = dst;
    list->ResourceBarrier(1, &b);
    cur = dst;
}

void uavBarrier(ID3D12GraphicsCommandList* list, ID3D12Resource* res) {
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
    b.UAV.pResource = res;
    list->ResourceBarrier(1, &b);
}

bool isMeshShaderActiveLocked() {
    if (!gState.ready.load(std::memory_order_acquire)) return false;
    if (gState.use20ByteVerts) return false;
    if (!gState.meshShaderUserEnabled) return false;
    if (!gState.meshShaderInitOk) return false;
    if (!gpu_terrain_mesh::isAvailable()) return false;
    return deviceContextForJni().meshShaderTier >= D3D12_MESH_SHADER_TIER_1;
}

void resetDescriptorCachesLocked() {
    for (UINT s = 0; s < kFrameSlots; ++s) {
        gState.hizCachedDepthRes[s] = nullptr;
        gState.hizCachedDepthFmt[s] = DXGI_FORMAT_UNKNOWN;
        gState.cullStaticDescValid[s] = false;
        gState.cullCachedHizRes[s] = nullptr;
        gState.transientTableCursor[s] = 0;
        for (UINT t = 0; t < kMaxTransientPassTables; ++t) {
            gState.meshPassCache[s][t] = {};
        }
    }
}

D3D12_CPU_DESCRIPTOR_HANDLE descCpu(UINT slot, UINT offset) {
    const UINT idx = slot * kDescriptorsPerSlot + offset;
    assert(idx < scene::kBindlessTerrainCount);
    if (gState.useBindlessHeap) {
        D3D12_CPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartCpu();
        h.ptr += static_cast<SIZE_T>(scene::kBindlessTerrainBase + idx) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-terrain] descCpu called without scene bindlessHeap\n");
    }
    return {};
}

D3D12_GPU_DESCRIPTOR_HANDLE descGpu(UINT slot, UINT offset) {
    const UINT idx = slot * kDescriptorsPerSlot + offset;
    assert(idx < scene::kBindlessTerrainCount);
    if (gState.useBindlessHeap) {
        D3D12_GPU_DESCRIPTOR_HANDLE h = scene::getBindlessHeapStartGpu();
        h.ptr += static_cast<UINT64>(scene::kBindlessTerrainBase + idx) * scene::getSrvDescSize();
        return h;
    }
    static bool sWarned = false;
    if (!sWarned) {
        sWarned = true;
        fprintf(stderr, "[dx12-terrain] descGpu called without scene bindlessHeap\n");
    }
    return {};
}

bool ensureTerrainHeapBound(CommandContext* ctx) {
    if (gState.useBindlessHeap) {
        ID3D12DescriptorHeap* bh = scene::getBindlessHeap();
        if (!bh) return false;
        ID3D12DescriptorHeap* heaps[] = { bh };
        ctx->commandList->SetDescriptorHeaps(1, heaps);
        // Mark drawHeap unbound so vanilla MC draws afterward rebind gCtx.drawHeap cleanly.
        ctx->drawHeapBound = false;
        return true;
    }
    return ensureDrawHeapBound(ctx);
}

void markSlotUsed(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (slot < kFrameSlots) {
        gState.slotPendingFence[slot] = dc.queueFenceValue + 1;
    }
}

void reclaimDeferredFreesLocked() {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    if (completed == UINT64_MAX) return;  // device removed

    size_t write = 0;
    bool reclaimedAny = false;
    for (size_t i = 0; i < gState.deferredFrees.size(); ++i) {
        const DeferredFree& df = gState.deferredFrees[i];
        if (completed >= df.fenceValue) {
            gState.freeList.push_back({ df.offset, df.count });
            gState.usedVertices -= df.count;
            if (gState.usedVertices < 0) gState.usedVertices = 0;
            reclaimedAny = true;
        } else {
            gState.deferredFrees[write++] = df;
        }
    }
    gState.deferredFrees.resize(write);

    if (reclaimedAny && gState.freeList.size() > 1) {
        std::sort(gState.freeList.begin(), gState.freeList.end(),
            [](const FreeBlock& a, const FreeBlock& b) { return a.offset < b.offset; });
        size_t out = 0;
        for (size_t i = 0; i < gState.freeList.size(); ++i) {
            if (out > 0 && gState.freeList[out - 1].offset + gState.freeList[out - 1].count == gState.freeList[i].offset) {
                gState.freeList[out - 1].count += gState.freeList[i].count;
            } else {
                gState.freeList[out++] = gState.freeList[i];
            }
        }
        gState.freeList.resize(out);
    }
}

void recycleStagingSlotIfDoneLocked(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence || slot >= kFrameSlots) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    if (completed == UINT64_MAX) return;  // device removed
    if (completed < gState.slotPendingFence[slot]) return;
    if (gState.slotCopyFence[slot] > 0) {
        uint64_t copyDone = completedCopyFenceValue();
        if (copyDone == UINT64_MAX || copyDone < gState.slotCopyFence[slot]) return;
    }
    ID3D12Resource* ring = gState.stagingRing[slot].Get();
    for (const auto& pc : gState.pendingCopies) {
        if (ring && pc.src == ring) return;
        for (const auto& ob : gState.overflow[slot]) {
            if (ob.res && pc.src == ob.res.Get()) return;
        }
    }
    gState.stagingCursor[slot] = 0;
    for (auto& ob : gState.overflow[slot]) {
        if (ob.res && ob.mapped && ob.size > 0 &&
            gState.overflowPoolBytes + ob.size <= kOverflowPoolMaxBytes) {
            gState.overflowPoolBytes += ob.size;
            gState.overflowPool.push_back(std::move(ob));
        } else if (ob.res && ob.mapped) {
            ob.res->Unmap(0, nullptr);
        }
    }
    gState.overflow[slot].clear();
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset) {
    if (size == 0) return false;
    UINT slot = gState.activeUploadSlot;
    if (!gState.stagingPtr[slot]) {
        // Lazily allocate legacy staging slot on first uploadVertices()/updateSection() call.
        // When using dx12_scene's batched staticUploadSlab, 0 bytes are allocated here.
        DeviceContext& dc = deviceContextForJni();
        if (dc.device) {
            ComPtr<ID3D12Resource> ring = createBufferRes(dc.device.Get(),
                D3D12_HEAP_TYPE_UPLOAD, kStagingSlotBytes, D3D12_RESOURCE_FLAG_NONE,
                D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_staging_lazy");
            if (ring) {
                D3D12_RANGE noRead{ 0, 0 };
                void* p = nullptr;
                if (SUCCEEDED(ring->Map(0, &noRead, &p)) && p) {
                    gState.stagingRing[slot] = std::move(ring);
                    gState.stagingPtr[slot] = static_cast<uint8_t*>(p);
                    gState.stagingCursor[slot] = 0;
                }
            }
        }
    }
    uint64_t cur = alignUp(gState.stagingCursor[slot], align);
    if (cur + size <= kStagingSlotBytes && gState.stagingPtr[slot]) {
        std::memcpy(gState.stagingPtr[slot] + cur, data, size);
        gState.stagingCursor[slot] = cur + size;
        outRes = gState.stagingRing[slot].Get();
        outOffset = cur;
        return true;
    }

    // Overflow: reuse a best-fit pooled UPLOAD buffer before allocating a new one
    uint64_t allocSize = alignUp(static_cast<uint64_t>(size), 65536);
    size_t bestIdx = SIZE_MAX;
    uint64_t bestSize = UINT64_MAX;
    for (size_t i = 0; i < gState.overflowPool.size(); ++i) {
        const auto& cand = gState.overflowPool[i];
        if (cand.res && cand.mapped && cand.size >= allocSize && cand.size < bestSize) {
            bestIdx = i;
            bestSize = cand.size;
        }
    }
    if (bestIdx != SIZE_MAX) {
        OverflowBuf reused = std::move(gState.overflowPool[bestIdx]);
        if (bestIdx + 1 < gState.overflowPool.size()) {
            gState.overflowPool[bestIdx] = std::move(gState.overflowPool.back());
        }
        gState.overflowPool.pop_back();
        gState.overflowPoolBytes -= reused.size;
        std::memcpy(reused.mapped, data, size);
        outRes = reused.res.Get();
        outOffset = 0;
        gState.overflow[slot].push_back(std::move(reused));
        return true;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    ComPtr<ID3D12Resource> ov = createBufferRes(dc.device.Get(),
        D3D12_HEAP_TYPE_UPLOAD, allocSize, D3D12_RESOURCE_FLAG_NONE,
        D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_overflow_staging");
    if (!ov) return false;
    void* mapped = nullptr;
    D3D12_RANGE noRead{ 0, 0 };
    if (FAILED(ov->Map(0, &noRead, &mapped)) || !mapped) return false;
    std::memcpy(mapped, data, size);
    outRes = ov.Get();
    outOffset = 0;
    gState.overflow[slot].push_back({ std::move(ov), allocSize, mapped });
    return true;
}

DXGI_FORMAT depthSrvFormat(DXGI_FORMAT fmt) {
    switch (fmt) {
        case DXGI_FORMAT_D32_FLOAT:
        case DXGI_FORMAT_R32_TYPELESS:
        case DXGI_FORMAT_R32_FLOAT:
            return DXGI_FORMAT_R32_FLOAT;
        case DXGI_FORMAT_D24_UNORM_S8_UINT:
        case DXGI_FORMAT_R24G8_TYPELESS:
            return DXGI_FORMAT_R24_UNORM_X8_TYPELESS;
        case DXGI_FORMAT_D16_UNORM:
        case DXGI_FORMAT_R16_TYPELESS:
            return DXGI_FORMAT_R16_UNORM;
        default:
            return DXGI_FORMAT_R32_FLOAT;
    }
}

bool createComputePipelines(ID3D12Device* dev) {
    ID3D12RootSignature* univRs = gState.univRootSig.Get();
    if (!univRs) {
        setErr("Universal root signature not initialized for compute pipelines");
        return false;
    }

    auto pass1Blob = compileShader(kHiZPass1Cs, "cs_5_1", nullptr, "gpu_terrain_hiz_pass1");
    auto pass2Blob = compileShader(kHiZPass2Cs, "cs_5_1", nullptr, "gpu_terrain_hiz_pass2");
    auto downBlob = compileShader(kHiZDownsampleCs, "cs_5_1", nullptr, "gpu_terrain_hiz_down");
    if (!pass1Blob || !pass2Blob || !downBlob) return false;

    static const char kHizRsId[] = "gpu_terrain_hiz_univ_v2";
    D3D12_COMPUTE_PIPELINE_STATE_DESC cpsd{};
    cpsd.pRootSignature = univRs;
    cpsd.CS = { pass1Blob->GetBufferPointer(), pass1Blob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kHizRsId, sizeof(kHizRsId) - 1, 0u),
            cpsd, IID_PPV_ARGS(&gState.hizPass1Pso)))) {
        setErr("Create HiZ pass1 PSO failed");
        return false;
    }
    cpsd.CS = { pass2Blob->GetBufferPointer(), pass2Blob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kHizRsId, sizeof(kHizRsId) - 1, 1u),
            cpsd, IID_PPV_ARGS(&gState.hizPass2Pso)))) {
        setErr("Create HiZ pass2 PSO failed");
        return false;
    }
    cpsd.CS = { downBlob->GetBufferPointer(), downBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kHizRsId, sizeof(kHizRsId) - 1, 2u),
            cpsd, IID_PPV_ARGS(&gState.hizDownsamplePso)))) {
        setErr("Create HiZ downsample PSO failed");
        return false;
    }

    static const char kCullRsId[] = "gpu_terrain_cull_univ_v2";
    auto cullBlob = compileShader(kCullCs, "cs_5_1", nullptr, "gpu_terrain_cull");
    if (!cullBlob) return false;
    cpsd.pRootSignature = univRs;
    cpsd.CS = { cullBlob->GetBufferPointer(), cullBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kCullRsId, sizeof(kCullRsId) - 1, 0u),
            cpsd, IID_PPV_ARGS(&gState.cullPso)))) {
        setErr("Create cull PSO failed");
        return false;
    }

    D3D_SHADER_MACRO transOnlyMacros[] = { { "TRANSLUCENT_ONLY", "1" }, { nullptr, nullptr } };
    auto cullTransBlob = compileShader(kCullCs, "cs_5_1", transOnlyMacros, "gpu_terrain_cull_translucent");
    if (!cullTransBlob) return false;
    cpsd.CS = { cullTransBlob->GetBufferPointer(), cullTransBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kCullRsId, sizeof(kCullRsId) - 1, 1u),
            cpsd, IID_PPV_ARGS(&gState.cullTranslucentOnlyPso)))) {
        setErr("Create translucent cull PSO failed");
        return false;
    }

    static const char kSortRsId[] = "gpu_terrain_sort_univ_v3";
    auto sortBlob = compileShader(kTranslucentSortCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort");
    auto sortInitBlob = compileShader(kTranslucentSortInitCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort_init");
    auto sortStepBlob = compileShader(kTranslucentSortStepCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort_step");
    auto sortLocalBlob = compileShader(kTranslucentSortLocalMergeCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort_local");
    auto sortScatterBlob = compileShader(kTranslucentSortScatterCs, "cs_5_1", nullptr, "gpu_terrain_translucent_sort_scatter");
    if (!sortBlob || !sortInitBlob || !sortStepBlob || !sortLocalBlob || !sortScatterBlob) return false;
    cpsd.pRootSignature = univRs;
    cpsd.CS = { sortBlob->GetBufferPointer(), sortBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 0u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortPso)))) {
        setErr("Create translucent sort PSO failed");
        return false;
    }
    cpsd.CS = { sortInitBlob->GetBufferPointer(), sortInitBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 1u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortInitPso)))) {
        setErr("Create translucent sort init PSO failed");
        return false;
    }
    cpsd.CS = { sortStepBlob->GetBufferPointer(), sortStepBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 2u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortStepPso)))) {
        setErr("Create translucent sort step PSO failed");
        return false;
    }
    cpsd.CS = { sortLocalBlob->GetBufferPointer(), sortLocalBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 3u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortLocalMergePso)))) {
        setErr("Create translucent sort local merge PSO failed");
        return false;
    }
    cpsd.CS = { sortScatterBlob->GetBufferPointer(), sortScatterBlob->GetBufferSize() };
    if (FAILED(psocache::getOrCreateComputePso(dev,
            psocache::computeComputePsoKey(cpsd, kSortRsId, sizeof(kSortRsId) - 1, 4u),
            cpsd, IID_PPV_ARGS(&gState.translucentSortScatterPso)))) {
        setErr("Create translucent sort scatter PSO failed");
        return false;
    }
    return true;
}

bool createGraphicsPipelines(ID3D12Device* dev) {
    ID3D12RootSignature* univRs = gState.univRootSig.Get();
    if (!univRs) {
        setErr("Universal root signature not initialized for graphics pipelines");
        return false;
    }

    // Command signature: 24-byte stride (1 root constant at Root 0 [b1] + DrawIndexed)
    D3D12_INDIRECT_ARGUMENT_DESC args[2] = {};
    args[0].Type = D3D12_INDIRECT_ARGUMENT_TYPE_CONSTANT;
    args[0].Constant.RootParameterIndex = 0;  // Universal root sig Root 0 = b1 constants
    args[0].Constant.DestOffsetIn32BitValues = 0;
    args[0].Constant.Num32BitValuesToSet = 1;

    args[1].Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW_INDEXED;

    D3D12_COMMAND_SIGNATURE_DESC csd{};
    csd.ByteStride = sizeof(GpuTerrainDrawCmd);
    csd.NumArgumentDescs = 2;
    csd.pArgumentDescs = args;
    if (FAILED(dev->CreateCommandSignature(&csd, univRs,
            IID_PPV_ARGS(&gState.cmdSig)))) {
        setErr("Create CommandSignature failed");
        return false;
    }

    std::string vsSrc = std::string(kTerrainVsHeader) +
        (gState.use20ByteVerts ? kTerrainVs20 : kTerrainVs16);
    auto vsBlob = compileShader(vsSrc.c_str(), "vs_5_1", nullptr, "gpu_terrain_vs");
    auto psSolidBlob = compileShader(kTerrainPsBody, "ps_5_1", nullptr, "gpu_terrain_ps_solid");
    D3D_SHADER_MACRO cutoutMacros[] = { { "CUTOUT_PASS", "1" }, { nullptr, nullptr } };
    auto psCutoutBlob = compileShader(kTerrainPsBody, "ps_5_1", cutoutMacros, "gpu_terrain_ps_cutout");
    if (!vsBlob || !psSolidBlob || !psCutoutBlob) return false;

    D3D12_INPUT_ELEMENT_DESC layout16[] = {
        { "POSITION", 0, DXGI_FORMAT_R32G32B32A32_UINT, 0, 0, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
    };
    D3D12_INPUT_ELEMENT_DESC layout20[] = {
        { "TEXCOORD", 0, DXGI_FORMAT_R32G32B32_UINT, 0, 0, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
        { "TEXCOORD", 1, DXGI_FORMAT_R32G32_FLOAT, 0, 12, D3D12_INPUT_CLASSIFICATION_PER_VERTEX_DATA, 0 },
    };

    for (int pass = 0; pass < 3; ++pass) {
        for (int hasDepth = 0; hasDepth < 2; ++hasDepth) {
            for (int revZ = 0; revZ < 2; ++revZ) {
                for (int flipY = 0; flipY < 2; ++flipY) {
                    D3D12_GRAPHICS_PIPELINE_STATE_DESC gpsd{};
                    gpsd.pRootSignature = univRs;
                    gpsd.VS = { vsBlob->GetBufferPointer(), vsBlob->GetBufferSize() };
                    // Translucent reuses psSolidBlob (no discard, preserves alpha + fog lerp).
                    ID3DBlob* ps = (pass == kPassCutout) ? psCutoutBlob.Get() : psSolidBlob.Get();
                    gpsd.PS = { ps->GetBufferPointer(), ps->GetBufferSize() };
                    auto& rt = gpsd.BlendState.RenderTarget[0];
                    if (pass == kPassTranslucent) {
                        rt.BlendEnable = TRUE;
                        rt.SrcBlend = D3D12_BLEND_SRC_ALPHA;
                        rt.DestBlend = D3D12_BLEND_INV_SRC_ALPHA;
                        rt.BlendOp = D3D12_BLEND_OP_ADD;
                        rt.SrcBlendAlpha = D3D12_BLEND_ONE;
                        rt.DestBlendAlpha = D3D12_BLEND_INV_SRC_ALPHA;
                        rt.BlendOpAlpha = D3D12_BLEND_OP_ADD;
                    }
                    rt.RenderTargetWriteMask = D3D12_COLOR_WRITE_ENABLE_ALL;
                    gpsd.SampleMask = UINT_MAX;
                    gpsd.RasterizerState.FillMode = D3D12_FILL_MODE_SOLID;
                    // MC 26.2 CUTOUT_TERRAIN and SOLID_TERRAIN both use BACK-face culling!
                    // Models like flowerbed_1 (pink_petals/wildflowers) and cross (flowers/grass)
                    // emit two coplanar opposite-facing quads (up+down, north+south, east+west) at
                    // identical coordinates; CULL_MODE_NONE causes them to Z-fight and flicker!
                    gpsd.RasterizerState.CullMode = D3D12_CULL_MODE_BACK;
                    gpsd.RasterizerState.FrontCounterClockwise = flipY ? FALSE : TRUE;
                    gpsd.RasterizerState.DepthClipEnable = TRUE;
                    gpsd.PrimitiveTopologyType = D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;
                    gpsd.NumRenderTargets = 1;
                    gpsd.RTVFormats[0] = DXGI_FORMAT_R8G8B8A8_UNORM;
                    gpsd.SampleDesc.Count = 1;

                    if (gState.use20ByteVerts) {
                        gpsd.InputLayout = { layout20, _countof(layout20) };
                    } else {
                        gpsd.InputLayout = { layout16, _countof(layout16) };
                    }

                    if (hasDepth) {
                        gpsd.DSVFormat = DXGI_FORMAT_D32_FLOAT;
                        gpsd.DepthStencilState.DepthEnable = TRUE;
                        gpsd.DepthStencilState.DepthWriteMask = (pass == kPassTranslucent)
                            ? D3D12_DEPTH_WRITE_MASK_ZERO
                            : D3D12_DEPTH_WRITE_MASK_ALL;
                        gpsd.DepthStencilState.DepthFunc = revZ
                            ? D3D12_COMPARISON_FUNC_GREATER_EQUAL
                            : D3D12_COMPARISON_FUNC_LESS_EQUAL;
                    } else {
                        gpsd.DSVFormat = DXGI_FORMAT_UNKNOWN;
                        gpsd.DepthStencilState.DepthEnable = FALSE;
                    }

                    static const char kGfxRsId[] = "gpu_terrain_gfx_univ_v3";
                    const uint32_t gfxVariant = static_cast<uint32_t>((pass << 3) | (hasDepth << 2) | (revZ << 1) | flipY);
                    const psocache::Key128 gfxKey = psocache::computeGraphicsPsoKey(
                        gpsd, kGfxRsId, sizeof(kGfxRsId) - 1, gfxVariant);
                    if (FAILED(psocache::getOrCreateGraphicsPso(dev, gfxKey, gpsd,
                            IID_PPV_ARGS(&gState.gfxPso[pass][hasDepth][revZ][flipY])))) {
                        setErr("CreateGraphicsPipelineState failed");
                        return false;
                    }
                }
            }
        }
    }
    return true;
}

bool ensureHiZTexture(ID3D12Device* dev, int w, int h) {
    if (w < 1) w = 1;
    if (h < 1) h = 1;
    if (gState.hizTex && gState.hizWidth == w && gState.hizHeight == h) {
        return true;
    }
    UINT mips = 1;
    int mw = w, mh = h;
    while ((mw > 1 || mh > 1) && mips < kHiZMipMax) {
        mw = std::max(1, mw >> 1);
        mh = std::max(1, mh >> 1);
        ++mips;
    }

    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = D3D12_HEAP_TYPE_DEFAULT;
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    rd.Width = static_cast<UINT64>(w);
    rd.Height = static_cast<UINT>(h);
    rd.DepthOrArraySize = 1;
    rd.MipLevels = static_cast<UINT16>(mips);
    rd.Format = DXGI_FORMAT_R32_FLOAT;
    rd.SampleDesc.Count = 1;
    rd.Flags = D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;

    ComPtr<ID3D12Resource> tex;
    if (FAILED(dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE, nullptr, IID_PPV_ARGS(&tex)))) {
        setErr("Create HiZ texture failed");
        return false;
    }
    gState.hizTex = std::move(tex);
    gState.hizWidth = w;
    gState.hizHeight = h;
    gState.hizMipCount = mips;
    gState.hizValid = false;
    gState.hizLastReverseZ = UINT32_MAX;
    gState.hizLastDepthRes = nullptr;
    gState.hizBuiltGeometryRevision = UINT64_MAX;

    // Pre-create and cache all Hi-Z mip SRV/UAV descriptors across all frame slots
    // for 2-pass LDS buildHiZ() (Pass 1: mips 0..5, Pass 2: mips 6..13).
    if (gState.useBindlessHeap ? (scene::getBindlessHeap() != nullptr) : (deviceContextForJni().drawHeap != nullptr)) {
        auto makeMipUav = [&](UINT slot, UINT descOff, UINT mipSlice) {
            D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
            uav.Format = DXGI_FORMAT_R32_FLOAT;
            uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
            uav.Texture2D.MipSlice = std::min(mipSlice, mips - 1);
            dev->CreateUnorderedAccessView(gState.hizTex.Get(), nullptr, &uav, descCpu(slot, descOff));
        };
        auto makeMipSrv = [&](UINT slot, UINT descOff, UINT mipSlice) {
            D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
            srv.Format = DXGI_FORMAT_R32_FLOAT;
            srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
            srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            srv.Texture2D.MostDetailedMip = std::min(mipSlice, mips - 1);
            srv.Texture2D.MipLevels = 1;
            dev->CreateShaderResourceView(gState.hizTex.Get(), &srv, descCpu(slot, descOff));
        };

        for (UINT s = 0; s < kFrameSlots; ++s) {
            // Pass 1 table [0..8]: t0 written dynamically on depthTex change, u0..u7 = mips 0..5 + dummies
            for (UINT i = 0; i < 8; ++i) {
                makeMipUav(s, kDescBaseHiZPass1 + 1 + i, (i < 6) ? i : 0u);
            }
            // Pass 2 table [9..17]: t0 = mip 5, u0..u7 = mips 6..13 (clamped to dummy mip 0 if <14)
            makeMipSrv(s, kDescBaseHiZPass2 + 0, 5u);
            for (UINT i = 0; i < 8; ++i) {
                UINT m = 6u + i;
                makeMipUav(s, kDescBaseHiZPass2 + 1 + i, (m < mips) ? m : 0u);
            }
            // Fallback table [18..26]: dummy UAVs for u1..u7 (t0, u0 updated per mip in >4K fallback)
            for (UINT i = 1; i < 8; ++i) {
                makeMipUav(s, kDescBaseHiZFallback + 1 + i, 0u);
            }

            gState.hizCachedDepthRes[s] = nullptr;
            gState.hizCachedDepthFmt[s] = DXGI_FORMAT_UNKNOWN;
            gState.cullCachedHizRes[s] = nullptr;
            for (UINT t = 0; t < kMaxTransientPassTables; ++t) {
                gState.meshPassCache[s][t].hizRes = nullptr;
                gState.meshPassCache[s][t].hizMips = 0;
            }
        }
    }
    return true;
}

}  // namespace

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool init(int maxVertices, int maxSections, bool use20ByteVerts) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (gState.ready) return true;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        setErr("D3D12 device not initialized");
        return false;
    }
    ID3D12Device* dev = dc.device.Get();

    gState.use20ByteVerts = use20ByteVerts;
    gState.vertexStride = use20ByteVerts ? 20u : 16u;
    gState.maxVertices = (maxVertices > 0) ? maxVertices : kDefaultMaxVertices;
    gState.maxSections = (maxSections > 0) ? maxSections : kDefaultMaxSections;
    gState.maxSolidArgs = static_cast<uint32_t>(gState.maxSections) * kMaxArgsFactor;
    gState.maxCutoutArgs = static_cast<uint32_t>(gState.maxSections) * kMaxArgsFactor;
    gState.maxTranslucentArgs = static_cast<uint32_t>(gState.maxSections);
    gState.sortKeyCapacity = nextPow2(std::max<uint32_t>(kSortFastN, gState.maxTranslucentArgs));
    gState.flushedTranslucentSections = 0;
    gState.countsZeroed = false;
    gState.lastError.clear();

    // 1. Mega-arena vertex buffer & 3. Section descriptor buffer (shared with dx12_scene when enabled)
    uint64_t arenaBytes = static_cast<uint64_t>(gState.maxVertices) * gState.vertexStride;
    uint64_t secBytes = static_cast<uint64_t>(gState.maxSections) * sizeof(GpuSectionDesc);
    bool wantShared = true;
    {
        char* shEnv = nullptr;
        size_t shEnvLen = 0;
        _dupenv_s(&shEnv, &shEnvLen, "DX12_SCENE_SHARED_TERRAIN");
        if (shEnv && shEnv[0] == '0' && shEnv[1] == '\0') {
            wantShared = false;
        }
        std::free(shEnv);
    }
    if (!scene::isReady()) {
        // Lazily initialize dx12_scene so universal root sig + bindlessHeap are always available.
        scene::init(gState.maxVertices, gState.maxSections, 65536, gState.use20ByteVerts);
    }
    ID3D12RootSignature* sRootSig = scene::getUniversalRootSignature();
    ID3D12DescriptorHeap* sBindless = scene::getBindlessHeap();
    if (!sRootSig || !sBindless) {
        setErr("dx12_scene universal root signature / bindlessHeap unavailable");
        return false;
    }
    gState.univRootSig = sRootSig;  // AddRef alias; dx12_scene retains ownership
    gState.univRootSigActive = true;
    gState.useBindlessHeap = true;
    bool canShare = false;
    if (wantShared && scene::isReady()) {
        ID3D12Resource* sArena = scene::getVertexArena();
        ID3D12Resource* sSec = scene::getSectionBuffer();
        if (sArena && sSec
            && scene::getVertexArenaBytes() >= arenaBytes
            && scene::getMaxSections() >= static_cast<uint32_t>(gState.maxSections)
            && scene::getVertexStrideBytes() == gState.vertexStride) {
            gState.vertexArena = sArena;   // AddRef alias; dx12_scene retains ownership
            gState.sectionBuffer = sSec;   // AddRef alias; dx12_scene retains ownership
            canShare = true;
        }
    }
    gState.sharedTerrain = canShare;
    if (!canShare) {
        gState.vertexArena = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, arenaBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_terrain_vertex_arena");
        if (!gState.vertexArena) return false;
    }

    // 2. Shared static quad index buffer (65536 quads = 393,216 R32_UINT indices = 1.5 MiB)
    uint64_t ibBytes = static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t);
    gState.indexBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, ibBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_terrain_index_buffer");
    gState.indexInitStaging = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, ibBytes,
        D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_index_staging");
    if (!gState.indexBuffer || !gState.indexInitStaging) return false;
    {
        uint32_t* dst = nullptr;
        D3D12_RANGE noRead{ 0, 0 };
        if (FAILED(gState.indexInitStaging->Map(0, &noRead, reinterpret_cast<void**>(&dst))) || !dst) {
            setErr("Map index staging failed");
            return false;
        }
        for (uint32_t q = 0; q < kMaxQuadsPerSectionBucket; ++q) {
            uint32_t v = q * 4u;
            uint32_t i = q * 6u;
            dst[i + 0] = v + 0u;
            dst[i + 1] = v + 1u;
            dst[i + 2] = v + 2u;
            dst[i + 3] = v + 2u;
            dst[i + 4] = v + 3u;
            dst[i + 5] = v + 0u;
        }
        gState.indexInitStaging->Unmap(0, nullptr);
        gState.indexBufReady = false;
    }

    // 3. Section descriptor buffer (already aliased when sharedTerrain == true)
    if (!canShare) {
        gState.sectionBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, secBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_COMMON, "gpu_terrain_sections");
        if (!gState.sectionBuffer) return false;
    }

    // 4. Indirect argument buffers + translucent sort buffers + count buffer (3 uints: solid, cutout, translucent)
    uint64_t argBytes = static_cast<uint64_t>(gState.maxSolidArgs) * sizeof(GpuTerrainDrawCmd);
    uint64_t transArgBytes = static_cast<uint64_t>(gState.maxTranslucentArgs) * sizeof(GpuTerrainDrawCmd);
    uint64_t transKeyBytes = static_cast<uint64_t>(gState.sortKeyCapacity) * sizeof(uint32_t) * 2u;
    gState.solidArgBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, argBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_solid_args");
    gState.cutoutArgBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, argBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_cutout_args");
    gState.translucentArgBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, transArgBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_translucent_args");
    gState.translucentSortedArgBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, transArgBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_translucent_sorted_args");
    gState.translucentSortKeys = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, transKeyBytes,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_translucent_sort_keys");
    gState.countBuffer = createBufferRes(dev, D3D12_HEAP_TYPE_DEFAULT, 256,
        D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS, D3D12_RESOURCE_STATE_COMMON,
        "gpu_terrain_counts");
    if (!gState.solidArgBuffer || !gState.cutoutArgBuffer
        || !gState.translucentArgBuffer || !gState.translucentSortedArgBuffer
        || !gState.translucentSortKeys || !gState.countBuffer) return false;

    // 5. Per-frame-slot CBV ring (supports multiple passes per command list) & staging ring
    D3D12_RANGE noRead{ 0, 0 };
    uint64_t frameCbBytes = static_cast<uint64_t>(kMaxFrameUniformsPerSlot) * 256ull;
    for (UINT i = 0; i < kFrameSlots; ++i) {
        gState.frameUniformBuf[i] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, frameCbBytes,
            D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_frame_cb");
        if (!gState.frameUniformBuf[i]) return false;
        void* p = nullptr;
        if (FAILED(gState.frameUniformBuf[i]->Map(0, &noRead, &p))) return false;
        gState.frameUniformPtr[i] = static_cast<uint8_t*>(p);
        std::memset(p, 0, static_cast<size_t>(frameCbBytes));
        gState.frameUniformCursor[i] = 0;
        gState.frameUniformActiveOffset[i] = 0;
        if (!gState.sharedTerrain) {
            gState.stagingRing[i] = createBufferRes(dev, D3D12_HEAP_TYPE_UPLOAD, kStagingSlotBytes,
                D3D12_RESOURCE_FLAG_NONE, D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_staging");
            if (!gState.stagingRing[i]) return false;
            if (FAILED(gState.stagingRing[i]->Map(0, &noRead, &p))) return false;
            gState.stagingPtr[i] = static_cast<uint8_t*>(p);
        } else {
            gState.stagingRing[i].Reset();
            gState.stagingPtr[i] = nullptr;
        }
        gState.stagingCursor[i] = 0;
        gState.slotPendingFence[i] = 0;
        gState.slotCopyFence[i] = 0;
    }

    // 6. Dedicated CPU-only UAV heap (shader-visible descriptors live in shared drawHeap)
    D3D12_DESCRIPTOR_HEAP_DESC hd{};
    hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV;
    hd.NumDescriptors = 1;
    hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_NONE;
    if (FAILED(dev->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&gState.cpuUavHeap)))) {
        setErr("Create CPU-only UAV heap failed");
        return false;
    }

    // Pre-create CPU-only raw UAV for ClearUnorderedAccessViewUint on count buffer (3 uints: solid, cutout, translucent)
    {
        D3D12_UNORDERED_ACCESS_VIEW_DESC uavd{};
        uavd.Format = DXGI_FORMAT_R32_TYPELESS;
        uavd.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        uavd.Buffer.FirstElement = 0;
        uavd.Buffer.NumElements = 3;
        uavd.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
        dev->CreateUnorderedAccessView(gState.countBuffer.Get(), nullptr, &uavd,
            gState.cpuUavHeap->GetCPUDescriptorHandleForHeapStart());
    }

    // 7. Compile & create compute + graphics pipelines
    if (!createComputePipelines(dev)) return false;
    if (!createGraphicsPipelines(dev)) return false;

    // 7b. Initialize SM 6.5 Amplification + Mesh Shader fast path (optional)
    char* msEnv = nullptr;
    size_t msEnvLen = 0;
    _dupenv_s(&msEnv, &msEnvLen, "DX12_TERRAIN_MESH");
    gState.meshShaderEnvDisabled = (msEnv && msEnv[0] == '0' && msEnv[1] == '\0');
    std::free(msEnv);
    gState.meshShaderUserEnabled = !gState.meshShaderEnvDisabled;
    gState.meshShaderInitOk = false;
    gState.lastSectionCount = 0;
    resetDescriptorCachesLocked();
    if (!gState.use20ByteVerts && dc.meshShaderTier >= D3D12_MESH_SHADER_TIER_1) {
        gState.meshShaderInitOk = gpu_terrain_mesh::init(dev);
        if (gState.meshShaderInitOk) {
            dbgLogInfo("[gpu_terrain] SM 6.5 mesh shader path initialized (env=%s)",
                gState.meshShaderEnvDisabled ? "disabled" : "enabled");
        } else {
            dbgLogInfo("[gpu_terrain] SM 6.5 mesh shader init failed, falling back to ExecuteIndirect: %s",
                gpu_terrain_mesh::getLastError().c_str());
        }
    }

    // 8. Initialize allocator & section tracking
    {
        std::lock_guard<std::mutex> ulock(gState.uploadMutex);
        gState.freeList.clear();
        gState.freeList.push_back({ 0, gState.maxVertices });
        gState.deferredFrees.clear();
        gState.usedVertices = 0;
        gState.sectionValid.assign(static_cast<size_t>(gState.maxSections), 0);
        gState.sectionHasTranslucent.assign(static_cast<size_t>(gState.maxSections), 0);
        gState.activeSections.store(0, std::memory_order_release);
        gState.activeTranslucentSections.store(0, std::memory_order_release);
        gState.pendingCopies.clear();
    }
    gState.hizValid = false;
    gState.lastCmdCtx = nullptr;
    gState.ready.store(true, std::memory_order_release);

    std::fprintf(stderr,
        "[dx12-terrain] initialized: maxVerts=%d stride=%u maxSections=%d sharedArena=%s univRootSig=%s bindlessHeap=%s meshPath=%s\n",
        gState.maxVertices, gState.vertexStride, gState.maxSections,
        gState.sharedTerrain ? "true" : "false",
        gState.univRootSigActive ? "true" : "false",
        gState.useBindlessHeap ? "true" : "false",
        gState.meshShaderInitOk ? "true" : "false");
    return true;
}

void shutdown() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_relaxed) && !gState.vertexArena) return;
    gState.ready.store(false, std::memory_order_release);
    {
        std::string copyErr;
        waitCopyQueueIdle(copyErr);
    }

    for (UINT i = 0; i < kFrameSlots; ++i) {
        if (gState.frameUniformBuf[i] && gState.frameUniformPtr[i]) {
            gState.frameUniformBuf[i]->Unmap(0, nullptr);
        }
        gState.frameUniformPtr[i] = nullptr;
        gState.frameUniformBuf[i].Reset();
        gState.frameUniformCursor[i] = 0;
        gState.frameUniformActiveOffset[i] = 0;

        if (gState.stagingRing[i] && gState.stagingPtr[i]) {
            gState.stagingRing[i]->Unmap(0, nullptr);
        }
        gState.stagingPtr[i] = nullptr;
        gState.stagingRing[i].Reset();

        for (auto& ob : gState.overflow[i]) {
            if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
        }
        gState.overflow[i].clear();
    }
    for (auto& ob : gState.overflowPool) {
        if (ob.res && ob.mapped) ob.res->Unmap(0, nullptr);
    }
    gState.overflowPool.clear();
    gState.overflowPoolBytes = 0;

    for (int p = 0; p < 3; ++p)
        for (int d = 0; d < 2; ++d)
            for (int r = 0; r < 2; ++r)
                for (int f = 0; f < 2; ++f)
                    gState.gfxPso[p][d][r][f].Reset();

    gState.cmdSig.Reset();
    gState.translucentSortScatterPso.Reset();
    gState.translucentSortLocalMergePso.Reset();
    gState.translucentSortStepPso.Reset();
    gState.translucentSortInitPso.Reset();
    gState.translucentSortPso.Reset();
    gState.cullTranslucentOnlyPso.Reset();
    gState.cullPso.Reset();
    gState.hizDownsamplePso.Reset();
    gState.hizPass2Pso.Reset();
    gState.hizPass1Pso.Reset();
    gState.univRootSig.Reset();
    gState.univRootSigActive = false;
    gState.useBindlessHeap = false;
    gState.hizTex.Reset();
    gState.hizWidth = gState.hizHeight = 0;
    gState.hizMipCount = 0;
    gState.hizValid = false;
    gState.hizLastReverseZ = UINT32_MAX;
    gState.hizLastDepthRes = nullptr;
    gState.hizBuiltGeometryRevision = UINT64_MAX;
    gState.geometryRevision = 0;
    gState.hasLastFrameCamera = false;

    gState.cpuUavHeap.Reset();
    gState.countBuffer.Reset();
    gState.translucentSortKeys.Reset();
    gState.translucentSortedArgBuffer.Reset();
    gState.translucentArgBuffer.Reset();
    gState.cutoutArgBuffer.Reset();
    gState.solidArgBuffer.Reset();
    gState.sectionBuffer.Reset();
    gState.indexInitStaging.Reset();
    gState.indexBuffer.Reset();
    gState.indexBufReady = false;
    gState.vertexArena.Reset();
    gState.sharedTerrain = false;

    gState.freeList.clear();
    gState.deferredFrees.clear();
    gState.pendingCopies.clear();
    gState.sectionValid.clear();
    gState.sectionHasTranslucent.clear();
    gState.usedVertices = 0;
    gState.activeSections.store(0, std::memory_order_release);
    gState.activeTranslucentSections.store(0, std::memory_order_release);
    gState.flushedTranslucentSections = 0;
    gState.countsZeroed = false;
    gState.sortKeyCapacity = 0;
    gState.lastSectionCount = 0;
    gState.lastCmdCtx = nullptr;
    gState.meshShaderInitOk = false;
    resetDescriptorCachesLocked();
    gpu_terrain_mesh::shutdown();
}

bool isReady() {
    return gState.ready.load(std::memory_order_acquire);
}

int getMeshShaderTier() {
    return deviceContextForJni().meshShaderTier;
}

int getRaytracingTier() {
    return deviceContextForJni().raytracingTier;
}

bool isMeshShaderActive() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    return isMeshShaderActiveLocked();
}

void setMeshShaderEnabled(bool enabled) {
    std::lock_guard<std::mutex> lock(gState.mutex);
    gState.meshShaderUserEnabled = enabled;
}

int allocVertices(int vertexCount) {
    if (vertexCount <= 0) return -1;
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_acquire)) return -1;

    reclaimDeferredFreesLocked();

    int bestIdx = -1;
    int bestSize = INT_MAX;
    for (size_t i = 0; i < gState.freeList.size(); ++i) {
        if (gState.freeList[i].count >= vertexCount && gState.freeList[i].count < bestSize) {
            bestIdx = static_cast<int>(i);
            bestSize = gState.freeList[i].count;
            if (bestSize == vertexCount) break;
        }
    }
    if (bestIdx < 0) {
        setErr("Vertex mega-arena OOM");
        return -1;
    }

    int offset = gState.freeList[bestIdx].offset;
    gState.freeList[bestIdx].offset += vertexCount;
    gState.freeList[bestIdx].count -= vertexCount;
    if (gState.freeList[bestIdx].count == 0) {
        gState.freeList.erase(gState.freeList.begin() + bestIdx);
    }
    gState.usedVertices += vertexCount;
    return offset;
}

void freeVertices(int vertexOffset, int vertexCount) {
    if (vertexOffset < 0 || vertexCount <= 0) return;
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    DeviceContext& dc = deviceContextForJni();
    uint64_t fenceVal = dc.queueFence ? (dc.queueFenceValue + 1) : 0;
    gState.deferredFrees.push_back({ vertexOffset, vertexCount, fenceVal });
}

bool uploadVertices(const void* data, size_t byteSize, int dstVertexOffset, int vertexCount) {
    if (!data || dstVertexOffset < 0 || vertexCount < 0) return false;
    if (vertexCount == 0) return true;
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_acquire)) return false;

    uint64_t needed = static_cast<uint64_t>(vertexCount) * gState.vertexStride;
    uint64_t endVert = static_cast<uint64_t>(dstVertexOffset) + static_cast<uint64_t>(vertexCount);
    if (byteSize < needed || endVert > static_cast<uint64_t>(gState.maxVertices)) {
        setErr("uploadVertices out of bounds");
        return false;
    }

    ID3D12Resource* srcRes = nullptr;
    uint64_t srcOff = 0;
    if (!stageBytesLocked(data, static_cast<size_t>(needed), 16, srcRes, srcOff)) return false;

    gState.pendingCopies.push_back({
        srcRes, srcOff,
        gState.vertexArena.Get(),
        static_cast<uint64_t>(dstVertexOffset) * gState.vertexStride,
        needed
    });
    return true;
}

bool updateSection(int sectionIdx, const GpuSectionDesc& desc) {
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    if (!gState.ready.load(std::memory_order_acquire)) return false;
    if (sectionIdx < 0 || sectionIdx >= gState.maxSections) {
        setErr("updateSection index out of range");
        return false;
    }

    ID3D12Resource* srcRes = nullptr;
    uint64_t srcOff = 0;
    if (!stageBytesLocked(&desc, sizeof(GpuSectionDesc), 16, srcRes, srcOff)) return false;

    gState.pendingCopies.push_back({
        srcRes, srcOff,
        gState.sectionBuffer.Get(),
        static_cast<uint64_t>(sectionIdx) * sizeof(GpuSectionDesc),
        sizeof(GpuSectionDesc)
    });

    uint8_t wasValid = gState.sectionValid[sectionIdx];
    uint8_t nowValid = (desc.flags & kSectionFlagValid) ? 1u : 0u;
    if (wasValid != nowValid) {
        gState.sectionValid[sectionIdx] = nowValid;
        gState.activeSections.fetch_add(nowValid ? 1 : -1, std::memory_order_release);
    }
    uint8_t wasTrans = gState.sectionHasTranslucent[sectionIdx];
    uint8_t nowTrans = (nowValid && (desc.flags & kSectionFlagHasTranslucent) && desc.translucentQuadCount > 0u) ? 1u : 0u;
    if (wasTrans != nowTrans) {
        gState.sectionHasTranslucent[sectionIdx] = nowTrans;
        gState.activeTranslucentSections.fetch_add(nowTrans ? 1 : -1, std::memory_order_release);
    }
    return true;
}

void removeSection(int sectionIdx) {
    GpuSectionDesc zero{};
    updateSection(sectionIdx, zero);
}

void ensureIndexBufferReadyLocked(CommandContext* ctx) {
    if (gState.indexBufReady || !gState.indexInitStaging || !ctx || !ctx->commandList) return;
    ID3D12GraphicsCommandList* list = ctx->commandList;
    bool copiedViaCopyQueue = false;
    if (isCopyQueueEnabled() && gState.indexState == D3D12_RESOURCE_STATE_COMMON) {
        CopyBufferRegionOp op{};
        op.src = gState.indexInitStaging.Get();
        op.srcOffset = 0;
        op.dst = gState.indexBuffer.Get();
        op.dstOffset = 0;
        op.size = static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t);
        UINT64 copyFv = submitCopyQueueBatch(&op, 1);
        if (copyFv > 0) {
            directQueueWaitForCopy(copyFv);
            UINT slot = ctx->currentListSlot % kFrameSlots;
            std::lock_guard<std::mutex> ulock(gState.uploadMutex);
            gState.overflow[slot].push_back({ std::move(gState.indexInitStaging), 0, nullptr });
            markSlotUsed(slot);
            gState.slotCopyFence[slot] = std::max(gState.slotCopyFence[slot], copyFv);
            copiedViaCopyQueue = true;
        }
    }
    if (!copiedViaCopyQueue) {
        transitionBuf(list, gState.indexBuffer.Get(), gState.indexState, D3D12_RESOURCE_STATE_COPY_DEST);
        list->CopyBufferRegion(gState.indexBuffer.Get(), 0, gState.indexInitStaging.Get(), 0,
            static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t));
        transitionBuf(list, gState.indexBuffer.Get(), gState.indexState, D3D12_RESOURCE_STATE_INDEX_BUFFER);
        // Release staging once GPU completes via overflow list on current slot
        UINT slot = ctx->currentListSlot % kFrameSlots;
        std::lock_guard<std::mutex> ulock(gState.uploadMutex);
        gState.overflow[slot].push_back({ std::move(gState.indexInitStaging), 0, nullptr });
        markSlotUsed(slot);
    }
    gState.indexBufReady = true;
}

void flushUploads(CommandContext* ctx) {
    if (!ctx || !ctx->commandList) return;
    { std::string flushErr; flushPendingEndRenderPass(ctx, flushErr); }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    syncCommandListGeneration(ctx);
    ID3D12GraphicsCommandList* list = ctx->commandList;

    ensureIndexBufferReadyLocked(ctx);

    std::vector<PendingCopy> copies;
    UINT flushedSlot = 0;
    int activeTransSnapshot = 0;
    {
        std::lock_guard<std::mutex> ulock(gState.uploadMutex);
        if (gState.pendingCopies.empty()) return;
        copies.swap(gState.pendingCopies);
        activeTransSnapshot = gState.activeTranslucentSections.load(std::memory_order_relaxed);
        flushedSlot = gState.activeUploadSlot;
        markSlotUsed(flushedSlot);
        UINT nextSlot = (ctx->currentListSlot + 1) % kFrameSlots;
        gState.activeUploadSlot = nextSlot;
        recycleStagingSlotIfDoneLocked(nextSlot);
    }

    bool touchVerts = false;
    bool touchSecs = false;
    for (const auto& c : copies) {
        if (c.dst == gState.vertexArena.Get()) touchVerts = true;
        if (c.dst == gState.sectionBuffer.Get()) touchSecs = true;
    }

    // Fast path: offload staging -> DEFAULT buffer copies to dedicated D3D12 COPY queue
    // when destination buffers are in COMMON state on this command list (zero barriers on DIRECT).
    bool usedCopyQueue = false;
    if (isCopyQueueEnabled() &&
        (!touchVerts || gState.vertexState == D3D12_RESOURCE_STATE_COMMON) &&
        (!touchSecs || gState.sectionState == D3D12_RESOURCE_STATE_COMMON)) {
        std::vector<CopyBufferRegionOp> ops;
        ops.reserve(copies.size());
        for (const auto& c : copies) {
            ops.push_back({ c.src, c.srcOffset, c.dst, c.dstOffset, c.size });
        }
        UINT64 copyFv = submitCopyQueueBatch(ops.data(), ops.size());
        if (copyFv > 0) {
            directQueueWaitForCopy(copyFv);
            {
                std::lock_guard<std::mutex> ulock(gState.uploadMutex);
                gState.slotCopyFence[flushedSlot] = std::max(gState.slotCopyFence[flushedSlot], copyFv);
            }
            usedCopyQueue = true;
        }
    }

    if (!usedCopyQueue) {
        D3D12_RESOURCE_BARRIER barriers[2];
        UINT bCount = 0;
        auto pushTransition = [&](ID3D12Resource* res, D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
            if (!res || cur == dst) return;
            D3D12_RESOURCE_BARRIER& b = barriers[bCount++];
            b = {};
            b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b.Transition.pResource = res;
            b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b.Transition.StateBefore = cur;
            b.Transition.StateAfter = dst;
            cur = dst;
        };

        if (touchVerts) pushTransition(gState.vertexArena.Get(), gState.vertexState, D3D12_RESOURCE_STATE_COPY_DEST);
        if (touchSecs) pushTransition(gState.sectionBuffer.Get(), gState.sectionState, D3D12_RESOURCE_STATE_COPY_DEST);
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
            bCount = 0;
        }

        for (const auto& c : copies) {
            list->CopyBufferRegion(c.dst, c.dstOffset, c.src, c.srcOffset, c.size);
        }

        if (touchVerts) {
            D3D12_RESOURCE_STATES dstVertState = isMeshShaderActiveLocked()
                ? D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                : D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER;
            pushTransition(gState.vertexArena.Get(), gState.vertexState, dstVertState);
        }
        if (touchSecs) {
            pushTransition(gState.sectionBuffer.Get(), gState.sectionState,
                D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        }
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
        }
    }
    if (touchSecs) {
        gState.flushedTranslucentSections = activeTransSnapshot;
    }
    if (touchVerts || touchSecs) {
        ++gState.geometryRevision;
        gState.hizValid = false;
    }
}

bool setFrameUniforms(CommandContext* ctx, const GpuFrameUniforms& uniforms) {
    if (!ctx) return false;
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return false;

    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    if (!gState.frameUniformPtr[slot]) return false;
    UINT slice = gState.frameUniformCursor[slot];
    if (slice >= kMaxFrameUniformsPerSlot) {
        static bool sWarnedFrameCbvOverflow = false;
        if (!sWarnedFrameCbvOverflow) {
            sWarnedFrameCbvOverflow = true;
            dbgLogInfo("[gpu_terrain] frameUniformCursor hit cap (%u) in slot %u; clamping to last slice",
                kMaxFrameUniformsPerSlot, slot);
        }
        slice = kMaxFrameUniformsPerSlot - 1;
    } else {
        gState.frameUniformCursor[slot] = slice + 1;
    }
    UINT byteOff = slice * 256u;
    gState.frameUniformActiveOffset[slot] = byteOff;
    std::memcpy(gState.frameUniformPtr[slot] + byteOff, &uniforms, sizeof(GpuFrameUniforms));
    std::memcpy(&gState.lastFrameFlags, &uniforms.flags, sizeof(uint32_t));
    std::memcpy(gState.lastFrameViewProj, uniforms.viewProj, sizeof(gState.lastFrameViewProj));
    gState.lastFrameCamSecX = uniforms.camSecX;
    gState.lastFrameCamSecY = uniforms.camSecY;
    gState.lastFrameCamSecZ = uniforms.camSecZ;
    gState.lastFrameCamFracX = uniforms.camFracX;
    gState.lastFrameCamFracY = uniforms.camFracY;
    gState.lastFrameCamFracZ = uniforms.camFracZ;
    gState.hasLastFrameCamera = true;
    return true;
}

void buildHiZ(CommandContext* ctx, Dx12Object* depthTex, int depthWidth, int depthHeight) {
    if (!ctx || !ctx->commandList || !depthTex || !depthTex->resource) return;
    { std::string flushErr; flushPendingEndRenderPass(ctx, flushErr); }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    // Hi-Z only culls terrain; skip texture ensure/rebuild on empty (sky-only) scenes.
    if (gState.activeSections.load(std::memory_order_acquire) <= 0) {
        gState.hizValid = false;
        return;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return;
    ID3D12Device* dev = dc.device.Get();
    ID3D12GraphicsCommandList* list = ctx->commandList;

    if (!ensureHiZTexture(dev, depthWidth, depthHeight)) return;
    syncCommandListGeneration(ctx);

    uint32_t isReverseZ = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1u : 0u;

    // Hi-Z only culls terrain. When the camera pose, viewport, reverse-Z flag, depth
    // resource, and uploaded terrain geometry are all unchanged, the previous pyramid
    // remains valid in NON_PIXEL_SHADER_RESOURCE (D3D12 preserves read-only contents
    // across command lists), so skip the entire compute rebuild + heap switch.
    if (gState.hizValid
        && gState.hasLastFrameCamera
        && gState.hizBuiltGeometryRevision == gState.geometryRevision
        && gState.hizLastReverseZ == isReverseZ
        && gState.hizLastDepthRes == depthTex->resource.Get()
        && gState.hizLastCamSecX == gState.lastFrameCamSecX
        && gState.hizLastCamSecY == gState.lastFrameCamSecY
        && gState.hizLastCamSecZ == gState.lastFrameCamSecZ
        && gState.hizLastCamFracX == gState.lastFrameCamFracX
        && gState.hizLastCamFracY == gState.lastFrameCamFracY
        && gState.hizLastCamFracZ == gState.lastFrameCamFracZ
        && std::memcmp(gState.hizLastViewProj, gState.lastFrameViewProj, sizeof(gState.lastFrameViewProj)) == 0) {
        return;
    }

    UINT slot = ctx->currentListSlot % kFrameSlots;
    markSlotUsed(slot);

    // Transition source depth texture to NON_PIXEL_SHADER_RESOURCE
    transitionTextureTo(ctx, depthTex, D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);

    // Transition entire Hi-Z texture to UNORDERED_ACCESS for mip generation
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = gState.hizTex.Get();
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
    list->ResourceBarrier(1, &b);

    if (!ensureTerrainHeapBound(ctx)) return;
    list->SetComputeRootSignature(gState.univRootSig.Get());

    int curW = gState.hizWidth;
    int curH = gState.hizHeight;

    // Refresh source depth SRV for Pass 1 only when resource/format changes.
    DXGI_FORMAT fmt = depthSrvFormat(depthTex->dxgiFormat);
    if (gState.hizCachedDepthRes[slot] != depthTex->resource.Get()
        || gState.hizCachedDepthFmt[slot] != fmt) {
        D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = fmt;
        srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
        srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srv.Texture2D.MipLevels = 1;
        dev->CreateShaderResourceView(depthTex->resource.Get(), &srv, descCpu(slot, kDescBaseHiZPass1));
        gState.hizCachedDepthRes[slot] = depthTex->resource.Get();
        gState.hizCachedDepthFmt[slot] = fmt;
    }

    // Pass 1: copy depth -> mip 0 and LDS-reduce mips 1..5 in a single dispatch.
    const UINT p1Mips = std::min<UINT>(6u, gState.hizMipCount);
    {
        uint32_t consts[6] = {
            static_cast<uint32_t>(std::max(1, depthWidth)),
            static_cast<uint32_t>(std::max(1, depthHeight)),
            static_cast<uint32_t>(curW),
            static_cast<uint32_t>(curH),
            isReverseZ,
            p1Mips
        };
        list->SetPipelineState(gState.hizPass1Pso.Get());
        list->SetComputeRoot32BitConstants(0, 6, consts, 0);
        list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseHiZPass1 + 0));
        list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseHiZPass1 + 1));
        list->Dispatch((curW + 31) / 32, (curH + 31) / 32, 1);
    }

    if (gState.hizMipCount <= p1Mips) {
        // Tiny texture (<= 32x32): all mips completed in Pass 1.
        D3D12_RESOURCE_BARRIER allDone{};
        allDone.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        allDone.Transition.pResource = gState.hizTex.Get();
        allDone.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        allDone.Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        allDone.Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
        list->ResourceBarrier(1, &allDone);
    } else {
        int m5W = std::max(1, curW >> 5);
        int m5H = std::max(1, curH >> 5);
        int m6W = std::max(1, m5W >> 1);
        int m6H = std::max(1, m5H >> 1);

        // Transition mip 5 UAV -> NON_PIXEL_SHADER_RESOURCE so Pass 2 can read it.
        D3D12_RESOURCE_BARRIER m5b{};
        m5b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        m5b.Transition.pResource = gState.hizTex.Get();
        m5b.Transition.Subresource = 5u;
        m5b.Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        m5b.Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
        list->ResourceBarrier(1, &m5b);

        if (m6W <= 64 && m6H <= 64) {
            // Pass 2 (all resolutions up to 4096x4096): single-group LDS reduction mips 6..N-1.
            UINT p2Mips = gState.hizMipCount - p1Mips;
            uint32_t consts[6] = {
                static_cast<uint32_t>(m5W),
                static_cast<uint32_t>(m5H),
                static_cast<uint32_t>(m6W),
                static_cast<uint32_t>(m6H),
                isReverseZ,
                p2Mips
            };
            list->SetPipelineState(gState.hizPass2Pso.Get());
            list->SetComputeRoot32BitConstants(0, 6, consts, 0);
            list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseHiZPass2 + 0));
            list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseHiZPass2 + 1));
            list->Dispatch(1, 1, 1);

            // Batch transition all remaining UAV mips (0..4, 6..N-1) -> NON_PIXEL_SHADER_RESOURCE.
            D3D12_RESOURCE_BARRIER rem[kHiZMipMax] = {};
            UINT remCount = 0;
            for (UINT mip = 0; mip < gState.hizMipCount; ++mip) {
                if (mip == 5u) continue;
                rem[remCount].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                rem[remCount].Transition.pResource = gState.hizTex.Get();
                rem[remCount].Transition.Subresource = mip;
                rem[remCount].Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
                rem[remCount].Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
                ++remCount;
            }
            if (remCount > 0) {
                list->ResourceBarrier(remCount, rem);
            }
        } else {
            // Fallback for >4096x4096: per-mip conservative downsample using kDescBaseHiZFallback.
            list->SetPipelineState(gState.hizDownsamplePso.Get());
            int pw = m5W;
            int ph = m5H;
            for (UINT mip = 6u; mip < gState.hizMipCount; ++mip) {
                int nw = std::max(1, pw >> 1);
                int nh = std::max(1, ph >> 1);

                D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
                srv.Format = DXGI_FORMAT_R32_FLOAT;
                srv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
                srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
                srv.Texture2D.MostDetailedMip = mip - 1;
                srv.Texture2D.MipLevels = 1;
                dev->CreateShaderResourceView(gState.hizTex.Get(), &srv, descCpu(slot, kDescBaseHiZFallback));

                D3D12_UNORDERED_ACCESS_VIEW_DESC uav{};
                uav.Format = DXGI_FORMAT_R32_FLOAT;
                uav.ViewDimension = D3D12_UAV_DIMENSION_TEXTURE2D;
                uav.Texture2D.MipSlice = mip;
                dev->CreateUnorderedAccessView(gState.hizTex.Get(), nullptr, &uav, descCpu(slot, kDescBaseHiZFallback + 1));

                uint32_t consts[6] = {
                    static_cast<uint32_t>(pw),
                    static_cast<uint32_t>(ph),
                    static_cast<uint32_t>(nw),
                    static_cast<uint32_t>(nh),
                    isReverseZ,
                    1u
                };
                list->SetComputeRoot32BitConstants(0, 6, consts, 0);
                list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseHiZFallback + 0));
                list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseHiZFallback + 1));
                list->Dispatch((nw + 7) / 8, (nh + 7) / 8, 1);

                D3D12_RESOURCE_BARRIER tb{};
                tb.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                tb.Transition.pResource = gState.hizTex.Get();
                tb.Transition.Subresource = mip;
                tb.Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
                tb.Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
                list->ResourceBarrier(1, &tb);

                pw = nw;
                ph = nh;
            }
            // Transition mips 0..4 UAV -> NON_PIXEL_SHADER_RESOURCE.
            D3D12_RESOURCE_BARRIER rem[5] = {};
            for (UINT mip = 0; mip < 5u; ++mip) {
                rem[mip].Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
                rem[mip].Transition.pResource = gState.hizTex.Get();
                rem[mip].Transition.Subresource = mip;
                rem[mip].Transition.StateBefore = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
                rem[mip].Transition.StateAfter = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE;
            }
            list->ResourceBarrier(5, rem);
        }
    }

    gState.hizValid = true;
    gState.hizLastReverseZ = isReverseZ;
    gState.hizLastDepthRes = depthTex->resource.Get();
    gState.hizBuiltGeometryRevision = gState.geometryRevision;
    if (gState.hasLastFrameCamera) {
        std::memcpy(gState.hizLastViewProj, gState.lastFrameViewProj, sizeof(gState.lastFrameViewProj));
        gState.hizLastCamSecX = gState.lastFrameCamSecX;
        gState.hizLastCamSecY = gState.lastFrameCamSecY;
        gState.hizLastCamSecZ = gState.lastFrameCamSecZ;
        gState.hizLastCamFracX = gState.lastFrameCamFracX;
        gState.hizLastCamFracY = gState.lastFrameCamFracY;
        gState.hizLastCamFracZ = gState.lastFrameCamFracZ;
    }
    ctx->currentPipeline = nullptr;
}

void dispatchCull(CommandContext* ctx, int maxSectionCount) {
    if (!ctx || !ctx->commandList || maxSectionCount <= 0) return;
    { std::string flushErr; flushPendingEndRenderPass(ctx, flushErr); }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    const bool useMesh = isMeshShaderActiveLocked();
    const int liveActive = gState.activeSections.load(std::memory_order_acquire);
    const int liveTrans = gState.activeTranslucentSections.load(std::memory_order_acquire);
    const int transUpperBound = std::max(liveTrans, gState.flushedTranslucentSections);
    const bool hasTranslucent = (transUpperBound > 0);

    // Sky-only / empty scene early-out: skip cullPso and sort dispatches when nothing
    // is active. Keep countBuffer zeroed once so ExecuteIndirect never reads stale counts.
    if (liveActive <= 0 && !hasTranslucent) {
        gState.lastSectionCount = 0;
        if (!gState.countsZeroed) {
            DeviceContext& dc = deviceContextForJni();
            if (dc.device && gState.countBuffer && gState.cpuUavHeap) {
                ID3D12Device* dev = dc.device.Get();
                ID3D12GraphicsCommandList* list = ctx->commandList;
                syncCommandListGeneration(ctx);
                UINT slot = ctx->currentListSlot % kFrameSlots;
                markSlotUsed(slot);
                if (!gState.cullStaticDescValid[slot]) {
                    D3D12_UNORDERED_ACCESS_VIEW_DESC cntUav{};
                    cntUav.Format = DXGI_FORMAT_R32_TYPELESS;
                    cntUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
                    cntUav.Buffer.NumElements = 3;
                    cntUav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
                    dev->CreateUnorderedAccessView(gState.countBuffer.Get(), nullptr, &cntUav,
                        descCpu(slot, kDescSlotCountClear));
                }
                if (ensureTerrainHeapBound(ctx)) {
                    transitionBuf(list, gState.countBuffer.Get(), gState.countState,
                        D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
                    const UINT zeros[4] = { 0, 0, 0, 0 };
                    list->ClearUnorderedAccessViewUint(
                        descGpu(slot, kDescSlotCountClear),
                        gState.cpuUavHeap->GetCPUDescriptorHandleForHeapStart(),
                        gState.countBuffer.Get(),
                        zeros, 0, nullptr);
                    transitionBuf(list, gState.countBuffer.Get(), gState.countState,
                        D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
                    gState.countsZeroed = true;
                }
            }
        }
        return;
    }

    UINT clampedCount = static_cast<UINT>(std::min(maxSectionCount, gState.maxSections));
    gState.lastSectionCount = clampedCount;

    if (useMesh && !hasTranslucent) {
        return;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return;
    ID3D12Device* dev = dc.device.Get();
    ID3D12GraphicsCommandList* list = ctx->commandList;

    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    markSlotUsed(slot);

    // Ensure Hi-Z exists even before first buildHiZ so t1 SRV is always valid
    if (!gState.hizTex) {
        if (!ensureHiZTexture(dev, 1, 1)) return;
    }

    D3D12_RESOURCE_BARRIER barriers[8];
    UINT bCount = 0;
    auto queueTransition = [&](ID3D12Resource* res,
        D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
        if (!res || cur == dst) return;
        D3D12_RESOURCE_BARRIER& b = barriers[bCount++];
        b = {};
        b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
        b.Transition.pResource = res;
        b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
        b.Transition.StateBefore = cur;
        b.Transition.StateAfter = dst;
        cur = dst;
    };
    auto flushBarriers = [&]() {
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
            bCount = 0;
        }
    };

    queueTransition(gState.sectionBuffer.Get(), gState.sectionState,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    if (!useMesh) {
        queueTransition(gState.solidArgBuffer.Get(), gState.solidArgState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        queueTransition(gState.cutoutArgBuffer.Get(), gState.cutoutArgState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    }
    if (hasTranslucent) {
        queueTransition(gState.translucentArgBuffer.Get(), gState.translucentArgState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        queueTransition(gState.translucentSortKeys.Get(), gState.translucentSortKeysState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    }
    queueTransition(gState.countBuffer.Get(), gState.countState,
        D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
    flushBarriers();

    // Cache static cull & sort descriptors; refresh t1 (Hi-Z) only when hizTex changes.
    if (!gState.cullStaticDescValid[slot]) {
        D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = DXGI_FORMAT_UNKNOWN;
        srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srv.Buffer.NumElements = static_cast<UINT>(gState.maxSections);
        srv.Buffer.StructureByteStride = sizeof(GpuSectionDesc);
        dev->CreateShaderResourceView(gState.sectionBuffer.Get(), &srv, descCpu(slot, kDescBaseCull + 0));

        D3D12_UNORDERED_ACCESS_VIEW_DESC argUav{};
        argUav.Format = DXGI_FORMAT_UNKNOWN;
        argUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        argUav.Buffer.NumElements = gState.maxSolidArgs;
        argUav.Buffer.StructureByteStride = sizeof(GpuTerrainDrawCmd);
        dev->CreateUnorderedAccessView(gState.solidArgBuffer.Get(), nullptr, &argUav, descCpu(slot, kDescBaseCull + 2));

        argUav.Buffer.NumElements = gState.maxCutoutArgs;
        dev->CreateUnorderedAccessView(gState.cutoutArgBuffer.Get(), nullptr, &argUav, descCpu(slot, kDescBaseCull + 3));

        D3D12_UNORDERED_ACCESS_VIEW_DESC cntUav{};
        cntUav.Format = DXGI_FORMAT_R32_TYPELESS;
        cntUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        cntUav.Buffer.NumElements = 3;
        cntUav.Buffer.Flags = D3D12_BUFFER_UAV_FLAG_RAW;
        dev->CreateUnorderedAccessView(gState.countBuffer.Get(), nullptr, &cntUav, descCpu(slot, kDescBaseCull + 4));
        dev->CreateUnorderedAccessView(gState.countBuffer.Get(), nullptr, &cntUav, descCpu(slot, kDescSlotCountClear));

        argUav.Buffer.NumElements = gState.maxTranslucentArgs;
        dev->CreateUnorderedAccessView(gState.translucentArgBuffer.Get(), nullptr, &argUav, descCpu(slot, kDescBaseCull + 5));

        D3D12_UNORDERED_ACCESS_VIEW_DESC keyUav{};
        keyUav.Format = DXGI_FORMAT_UNKNOWN;
        keyUav.ViewDimension = D3D12_UAV_DIMENSION_BUFFER;
        keyUav.Buffer.NumElements = gState.sortKeyCapacity;
        keyUav.Buffer.StructureByteStride = sizeof(uint32_t) * 2u;
        dev->CreateUnorderedAccessView(gState.translucentSortKeys.Get(), nullptr, &keyUav, descCpu(slot, kDescBaseCull + 6));

        // Translucent sort descriptor table [t0=rawArgs, t1=counts, u0=sortedArgs, u1=sortKeys]
        D3D12_SHADER_RESOURCE_VIEW_DESC rawArgSrv{};
        rawArgSrv.Format = DXGI_FORMAT_UNKNOWN;
        rawArgSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        rawArgSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        rawArgSrv.Buffer.NumElements = gState.maxTranslucentArgs;
        rawArgSrv.Buffer.StructureByteStride = sizeof(GpuTerrainDrawCmd);
        dev->CreateShaderResourceView(gState.translucentArgBuffer.Get(), &rawArgSrv, descCpu(slot, kDescBaseSort + 0));

        D3D12_SHADER_RESOURCE_VIEW_DESC cntSrv{};
        cntSrv.Format = DXGI_FORMAT_R32_TYPELESS;
        cntSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        cntSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        cntSrv.Buffer.NumElements = 3;
        cntSrv.Buffer.Flags = D3D12_BUFFER_SRV_FLAG_RAW;
        dev->CreateShaderResourceView(gState.countBuffer.Get(), &cntSrv, descCpu(slot, kDescBaseSort + 1));

        dev->CreateUnorderedAccessView(gState.translucentSortedArgBuffer.Get(), nullptr, &argUav, descCpu(slot, kDescBaseSort + 2));
        dev->CreateUnorderedAccessView(gState.translucentSortKeys.Get(), nullptr, &keyUav, descCpu(slot, kDescBaseSort + 3));

        gState.cullStaticDescValid[slot] = true;
    }
    if (gState.cullCachedHizRes[slot] != gState.hizTex.Get()) {
        D3D12_SHADER_RESOURCE_VIEW_DESC hizSrv{};
        hizSrv.Format = DXGI_FORMAT_R32_FLOAT;
        hizSrv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
        hizSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        hizSrv.Texture2D.MipLevels = gState.hizMipCount;
        dev->CreateShaderResourceView(gState.hizTex.Get(), &hizSrv, descCpu(slot, kDescBaseCull + 1));
        gState.cullCachedHizRes[slot] = gState.hizTex.Get();
    }

    if (!ensureTerrainHeapBound(ctx)) return;

    // Zero count buffer (solid=0, cutout=0, translucent=0) via ClearUnorderedAccessViewUint
    const UINT zeros[4] = { 0, 0, 0, 0 };
    list->ClearUnorderedAccessViewUint(
        descGpu(slot, kDescSlotCountClear),
        gState.cpuUavHeap->GetCPUDescriptorHandleForHeapStart(),
        gState.countBuffer.Get(),
        zeros, 0, nullptr);
    uavBarrier(list, gState.countBuffer.Get());

    // When SM 6.5 AS+MS is active for solid/cutout, still run the lightweight
    // translucent-only cull + GPU bitonic sort so translucent stays sorted.
    list->SetComputeRootSignature(gState.univRootSig.Get());
    list->SetPipelineState(useMesh ? gState.cullTranslucentOnlyPso.Get() : gState.cullPso.Get());
    list->SetComputeRootConstantBufferView(1,
        gState.frameUniformBuf[slot]->GetGPUVirtualAddress() + gState.frameUniformActiveOffset[slot]);
    list->SetComputeRoot32BitConstant(0, gState.maxTranslucentArgs, 0);
    list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseCull + 0));
    list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseCull + 2));

    UINT groups = (clampedCount + 63u) / 64u;
    if (groups > 0) {
        list->Dispatch(groups, 1, 1);
        gState.countsZeroed = false;
    } else {
        gState.countsZeroed = true;
    }

    // Sort translucent draw commands back-to-front.
    // Fast path (<= 2048): single-dispatch LDS bitonic sort.
    // Large path (> 2048): multi-pass global bitonic sort up to sortKeyCapacity.
    if (hasTranslucent) {
        queueTransition(gState.translucentArgBuffer.Get(), gState.translucentArgState,
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        queueTransition(gState.countBuffer.Get(), gState.countState,
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        queueTransition(gState.translucentSortedArgBuffer.Get(), gState.translucentSortedArgState,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        // translucentSortKeys stays in UNORDERED_ACCESS; synchronize cull writes with sort reads/writes.
        {
            D3D12_RESOURCE_BARRIER& ub = barriers[bCount++];
            ub = {};
            ub.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV;
            ub.UAV.pResource = gState.translucentSortKeys.Get();
        }
        flushBarriers();

        list->SetComputeRootSignature(gState.univRootSig.Get());
        list->SetComputeRootDescriptorTable(2, descGpu(slot, kDescBaseSort + 0));
        list->SetComputeRootDescriptorTable(3, descGpu(slot, kDescBaseSort + 2));

        const uint32_t sortUpper = static_cast<uint32_t>(transUpperBound);
        if (sortUpper <= kSortFastN) {
            uint32_t sortConsts[4] = { gState.maxTranslucentArgs, 0u, 0u, kSortFastN };
            list->SetPipelineState(gState.translucentSortPso.Get());
            list->SetComputeRoot32BitConstants(0, 4, sortConsts, 0);
            list->Dispatch(1, 1, 1);
        } else {
            const uint32_t sortN = std::min<uint32_t>(nextPow2(sortUpper), gState.sortKeyCapacity);
            const uint32_t numBlocks = sortN / kSortFastN;

            // 1. Local 2048-element LDS sort + sentinel padding
            {
                uint32_t sortConsts[4] = { gState.maxTranslucentArgs, kSortFastN, 0u, sortN };
                list->SetPipelineState(gState.translucentSortInitPso.Get());
                list->SetComputeRoot32BitConstants(0, 4, sortConsts, 0);
                list->Dispatch(numBlocks, 1, 1);
                uavBarrier(list, gState.translucentSortKeys.Get());
            }

            // 2. Global bitonic merge stages (k = 4096..sortN)
            const uint32_t stepGroups = ((sortN >> 1u) + 255u) / 256u;
            for (uint32_t k = kSortFastN << 1u; k <= sortN; k <<= 1u) {
                list->SetPipelineState(gState.translucentSortStepPso.Get());
                for (uint32_t j = k >> 1u; j >= kSortFastN; j >>= 1u) {
                    uint32_t sortConsts[4] = { gState.maxTranslucentArgs, k, j, sortN };
                    list->SetComputeRoot32BitConstants(0, 4, sortConsts, 0);
                    list->Dispatch(stepGroups, 1, 1);
                    uavBarrier(list, gState.translucentSortKeys.Get());
                }
                // Fuse remaining j = 1024..1 within each 2048-element block in LDS.
                uint32_t localConsts[4] = { gState.maxTranslucentArgs, k, 0u, sortN };
                list->SetPipelineState(gState.translucentSortLocalMergePso.Get());
                list->SetComputeRoot32BitConstants(0, 4, localConsts, 0);
                list->Dispatch(numBlocks, 1, 1);
                uavBarrier(list, gState.translucentSortKeys.Get());
            }

            // 3. Scatter sorted commands into translucentSortedArgBuffer
            {
                const uint32_t scatterCount = std::min<uint32_t>(
                    std::max(sortN, sortUpper), gState.maxTranslucentArgs);
                uint32_t scatterConsts[4] = { gState.maxTranslucentArgs, 0u, 0u, sortN };
                list->SetPipelineState(gState.translucentSortScatterPso.Get());
                list->SetComputeRoot32BitConstants(0, 4, scatterConsts, 0);
                list->Dispatch((scatterCount + 255u) / 256u, 1, 1);
            }
        }
    }

    // Transition outputs to INDIRECT_ARGUMENT for ExecuteIndirect
    if (!useMesh) {
        queueTransition(gState.solidArgBuffer.Get(), gState.solidArgState,
            D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
        queueTransition(gState.cutoutArgBuffer.Get(), gState.cutoutArgState,
            D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    }
    if (hasTranslucent) {
        queueTransition(gState.translucentSortedArgBuffer.Get(), gState.translucentSortedArgState,
            D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    }
    queueTransition(gState.countBuffer.Get(), gState.countState,
        D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT);
    flushBarriers();

    ctx->currentPipeline = nullptr;
}

static void recordRenderPassesLocked(CommandContext* ctx, const int* passes, int passCount,
    Dx12Object* atlasView, Dx12Object* lightmapView,
    bool hasDepth, int width, int height, bool allowMesh = true) {
    static uint32_t sDiagCount = 0;
    static uint64_t sLastDiagMs = 0;
    static uint32_t sEarlyRetMask = 0;
    const uint64_t nowMs = GetTickCount64();
    const bool diagPeriodic = (sDiagCount < 5) || (nowMs - sLastDiagMs >= 2000ull);
    auto logEarlyRet = [&](uint32_t bit, const char* reason) {
        if (diagPeriodic || !(sEarlyRetMask & bit)) {
            sEarlyRetMask |= bit;
            sLastDiagMs = nowMs;
            ++sDiagCount;
            dbgLogInfo("[gpu_terrain][diag] early-return=%s listOpen=%d inRP=%d allowMesh=%d ready=%d idxReady=%d cmdList6=%d hizTex=%d atlas=%d lightmap=%d active=%d lastSec=%u hizValid=%d",
                reason,
                (ctx && ctx->listOpen) ? 1 : 0,
                (ctx && ctx->inRenderPass) ? 1 : 0,
                allowMesh ? 1 : 0,
                gState.ready.load(std::memory_order_acquire) ? 1 : 0,
                gState.indexBufReady ? 1 : 0,
                (ctx && ctx->commandList6) ? 1 : 0,
                gState.hizTex ? 1 : 0,
                atlasView ? 1 : 0,
                lightmapView ? 1 : 0,
                gState.activeSections.load(std::memory_order_acquire),
                gState.lastSectionCount,
                gState.hizValid ? 1 : 0);
        }
    };

    if (passCount <= 0) return;
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass) {
        logEarlyRet(1u << 0, "ctx_or_rp");
        return;
    }
    if (!atlasView || !lightmapView) {
        logEarlyRet(1u << 1, "null_atlas_or_lm");
        return;
    }
    if (!gState.ready.load(std::memory_order_acquire)) {
        logEarlyRet(1u << 2, "not_ready");
        return;
    }

    const bool useMesh = allowMesh && isMeshShaderActiveLocked();
    if (!useMesh && !gState.indexBufReady) {
        logEarlyRet(1u << 3, "index_not_ready");
        return;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        logEarlyRet(1u << 4, "no_device");
        return;
    }
    ID3D12Device* dev = dc.device.Get();
    ID3D12GraphicsCommandList* list = ctx->commandList;

    syncCommandListGeneration(ctx);
    UINT slot = ctx->currentListSlot % kFrameSlots;
    if (slot >= kFrameSlots) {
        logEarlyRet(1u << 5, "bad_slot");
        return;
    }
    if (!gState.frameUniformBuf[slot] || !gState.sectionBuffer || !gState.vertexArena) {
        logEarlyRet(1u << 6, "null_core_bufs");
        return;
    }
    if (gState.maxSections <= 0 || gState.maxVertices <= 0) {
        logEarlyRet(1u << 7, "zero_capacity");
        return;
    }
    markSlotUsed(slot);

    auto isActiveTarget = [&](Dx12Object* tex) -> bool {
        if (!tex) return false;
        for (Dx12Object* rt : ctx->activeColorTargets) {
            if (rt == tex || (rt && rt->sourceTexture == tex)) return true;
        }
        return ctx->activeDepthTarget == tex ||
               (ctx->activeDepthTarget && ctx->activeDepthTarget->sourceTexture == tex);
    };

    constexpr D3D12_RESOURCE_STATES kTerrainTexSrvState =
        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
    if (atlasView->sourceTexture && atlasView->sourceTexture->resource &&
        !isActiveTarget(atlasView->sourceTexture)) {
        transitionTextureTo(ctx, atlasView->sourceTexture, kTerrainTexSrvState);
    }
    if (lightmapView->sourceTexture && lightmapView->sourceTexture->resource &&
        !isActiveTarget(lightmapView->sourceTexture)) {
        transitionTextureTo(ctx, lightmapView->sourceTexture, kTerrainTexSrvState);
    }

    int revZ = (gState.lastFrameFlags & kFrameFlagReverseZ) ? 1 : 0;
    int flipYIdx = (gState.lastFrameFlags & kFrameFlagFlipY) ? 1 : 0;
    D3D12_GPU_VIRTUAL_ADDRESS frameCbvAddr =
        gState.frameUniformBuf[slot]->GetGPUVirtualAddress() + gState.frameUniformActiveOffset[slot];

    // Allocate a unique transient 5-descriptor table for this batch in this command list
    // so multiple calls never overwrite earlier passes' atlas/lightmap views in-flight.
    bool tableWrapped = false;
    UINT tableIdx = gState.transientTableCursor[slot];
    if (tableIdx >= kMaxTransientPassTables) {
        tableIdx = kMaxTransientPassTables - 1;
        tableWrapped = true;
    } else {
        gState.transientTableCursor[slot] = tableIdx + 1;
    }
    UINT baseOff = kDescBaseTransient + tableIdx * 5;
    ID3D12Resource* atlasRes = (atlasView->sourceTexture && atlasView->sourceTexture->resource)
        ? atlasView->sourceTexture->resource.Get()
        : atlasView->resource.Get();
    ID3D12Resource* lightmapRes = (lightmapView->sourceTexture && lightmapView->sourceTexture->resource)
        ? lightmapView->sourceTexture->resource.Get()
        : lightmapView->resource.Get();
    const uint64_t atlasCpuPtr = atlasRes ? atlasView->cpuHandle.ptr : 0;
    const uint64_t lightmapCpuPtr = lightmapRes ? lightmapView->cpuHandle.ptr : 0;

    if (useMesh) {
        // Ensure Hi-Z exists even before first buildHiZ so t2 SRV is always valid.
        // hizTex is kept in NON_PIXEL_SHADER_RESOURCE outside buildHiZ().
        if (!gState.hizTex) {
            if (!ensureHiZTexture(dev, 1, 1)) {
                logEarlyRet(1u << 8, "hiz_create_failed");
                return;
            }
        }
        if (!gState.hizTex) {
            logEarlyRet(1u << 9, "hiz_null");
            return;
        }

        ID3D12GraphicsCommandList6* cmdList6 = ctx->commandList6;
        if (!cmdList6) {
            logEarlyRet(1u << 10, "cmdList6_null");
            return;
        }

        transitionBuf(list, gState.vertexArena.Get(), gState.vertexState,
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        transitionBuf(list, gState.sectionBuffer.Get(), gState.sectionState,
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);

        //   t0=sectionBuffer, t1=vertexArena, t2=hizTex, t3=atlasView, t4=lightmapView
        // Cached per (slot, tableIdx) so steady-state SOLID/CUTOUT passes skip
        // redundant CreateShaderResourceView / CopyDescriptorsSimple calls.
        auto& tc = gState.meshPassCache[slot][tableIdx];
        if (tableWrapped) {
            tc.meshAtlasCpuPtr = 0;
            tc.meshAtlasRes = nullptr;
            tc.meshLightmapCpuPtr = 0;
            tc.meshLightmapRes = nullptr;
        }
        if (tc.secRes != gState.sectionBuffer.Get()) {
            D3D12_SHADER_RESOURCE_VIEW_DESC secSrv{};
            secSrv.Format = DXGI_FORMAT_UNKNOWN;
            secSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
            secSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            secSrv.Buffer.NumElements = static_cast<UINT>(gState.maxSections);
            secSrv.Buffer.StructureByteStride = sizeof(GpuSectionDesc);
            dev->CreateShaderResourceView(gState.sectionBuffer.Get(), &secSrv, descCpu(slot, baseOff + 0));
            tc.secRes = gState.sectionBuffer.Get();
        }
        if (tc.vertRes != gState.vertexArena.Get()) {
            D3D12_SHADER_RESOURCE_VIEW_DESC vertSrv{};
            vertSrv.Format = DXGI_FORMAT_UNKNOWN;
            vertSrv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
            vertSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            vertSrv.Buffer.NumElements = static_cast<UINT>(gState.maxVertices);
            vertSrv.Buffer.StructureByteStride = 16;  // sizeof(uint4) == sizeof(GpuPackedVertex16)
            dev->CreateShaderResourceView(gState.vertexArena.Get(), &vertSrv, descCpu(slot, baseOff + 1));
            tc.vertRes = gState.vertexArena.Get();
            tc.indirectAtlasCpuPtr = 0;
            tc.indirectAtlasRes = nullptr;
        }
        if (tc.hizRes != gState.hizTex.Get() || tc.hizMips != gState.hizMipCount) {
            D3D12_SHADER_RESOURCE_VIEW_DESC hizSrv{};
            hizSrv.Format = DXGI_FORMAT_R32_FLOAT;
            hizSrv.ViewDimension = D3D12_SRV_DIMENSION_TEXTURE2D;
            hizSrv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
            hizSrv.Texture2D.MipLevels = gState.hizMipCount;
            dev->CreateShaderResourceView(gState.hizTex.Get(), &hizSrv, descCpu(slot, baseOff + 2));
            tc.hizRes = gState.hizTex.Get();
            tc.hizMips = gState.hizMipCount;
            tc.indirectLightmapCpuPtr = 0;
            tc.indirectLightmapRes = nullptr;
        }
        if (atlasCpuPtr != 0 && (tc.meshAtlasCpuPtr != atlasCpuPtr || tc.meshAtlasRes != atlasRes)) {
            dev->CopyDescriptorsSimple(1, descCpu(slot, baseOff + 3), atlasView->cpuHandle,
                D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            tc.meshAtlasCpuPtr = tableWrapped ? 0 : atlasCpuPtr;
            tc.meshAtlasRes = tableWrapped ? nullptr : atlasRes;
        }
        if (lightmapCpuPtr != 0 && (tc.meshLightmapCpuPtr != lightmapCpuPtr || tc.meshLightmapRes != lightmapRes)) {
            dev->CopyDescriptorsSimple(1, descCpu(slot, baseOff + 4), lightmapView->cpuHandle,
                D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
            tc.meshLightmapCpuPtr = tableWrapped ? 0 : lightmapCpuPtr;
            tc.meshLightmapRes = tableWrapped ? nullptr : lightmapRes;
        }

        if (!ensureTerrainHeapBound(ctx)) {
            logEarlyRet(1u << 11, "heap_bind_failed");
            return;
        }

        if (width > 0 && height > 0) {
            D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
            D3D12_RECT sc{ 0, 0, width, height };
            if (!ctx->viewportCacheValid ||
                ctx->viewportCache.TopLeftX != vp.TopLeftX ||
                ctx->viewportCache.TopLeftY != vp.TopLeftY ||
                ctx->viewportCache.Width != vp.Width ||
                ctx->viewportCache.Height != vp.Height ||
                ctx->viewportCache.MinDepth != vp.MinDepth ||
                ctx->viewportCache.MaxDepth != vp.MaxDepth) {
                list->RSSetViewports(1, &vp);
                ctx->viewportCache = vp;
                ctx->viewportCacheValid = true;
            }
            if (!ctx->scissorCacheValid ||
                ctx->scissorCache.left != sc.left ||
                ctx->scissorCache.top != sc.top ||
                ctx->scissorCache.right != sc.right ||
                ctx->scissorCache.bottom != sc.bottom) {
                list->RSSetScissorRects(1, &sc);
                ctx->scissorCache = sc;
                ctx->scissorCacheValid = true;
            }
        }

        const int liveActive = gState.activeSections.load(std::memory_order_acquire);
        uint32_t dispatchSections = gState.lastSectionCount > 0
            ? gState.lastSectionCount
            : static_cast<uint32_t>(std::max(0, liveActive));
        dispatchSections = std::min(dispatchSections, static_cast<uint32_t>(gState.maxSections));

        if (diagPeriodic || (dispatchSections == 0u && !(sEarlyRetMask & (1u << 12)))) {
            if (dispatchSections == 0u) sEarlyRetMask |= (1u << 12);
            sLastDiagMs = nowMs;
            ++sDiagCount;
            dbgLogInfo("[gpu_terrain][diag] listOpen=%d inRP=%d allowMesh=%d useMesh=%d cmdList6=%d slot=%u liveActive=%d lastSec=%u dispatchSec=%u hizValid=%d revZ=%d flipY=%d active=%d hizTex=%d atlasTex=%d lmTex=%d",
                ctx->listOpen ? 1 : 0,
                ctx->inRenderPass ? 1 : 0,
                allowMesh ? 1 : 0,
                useMesh ? 1 : 0,
                cmdList6 ? 1 : 0,
                slot,
                liveActive,
                gState.lastSectionCount,
                dispatchSections,
                gState.hizValid ? 1 : 0,
                revZ,
                flipYIdx,
                liveActive,
                gState.hizTex ? 1 : 0,
                atlasRes ? 1 : 0,
                lightmapRes ? 1 : 0);
        }

        D3D12_GPU_DESCRIPTOR_HANDLE srvTable = descGpu(slot, baseOff);
        for (int i = 0; i < passCount; ++i) {
            gpu_terrain_mesh::dispatchPass(
                cmdList6,
                frameCbvAddr,
                srvTable,
                passes[i],
                dispatchSections,
                hasDepth,
                revZ != 0,
                flipYIdx != 0,
                i == 0);
        }

        // Wave 5B: invalidate only state mutated by the mesh pass (root sig, PSO,
        // root CBV/SRV tables). Preserve OM targets, IA VB/IB/topology, and
        // viewport/scissor caches that we kept in sync above.
        ctx->cachedPso = nullptr;
        ctx->currentPipeline = nullptr;
        for (int i = 0; i < 16; ++i) {
            ctx->rootCbvCacheValid[i] = false;
        }
        ctx->srvTableCacheValid = false;
        ctx->srvTableRootIndex = UINT_MAX;
        ctx->srvCacheCount = 0;
        return;
    }

    if (!gState.indexBuffer || !gState.countBuffer || !gState.cmdSig || !gState.univRootSig) return;
    if (gState.vertexStride == 0) return;

    transitionBuf(list, gState.vertexArena.Get(), gState.vertexState,
        D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
    transitionBuf(list, gState.indexBuffer.Get(), gState.indexState,
        D3D12_RESOURCE_STATE_INDEX_BUFFER);
    transitionBuf(list, gState.sectionBuffer.Get(), gState.sectionState,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);

    // Only rewrite indirect SRVs when they change; invalidate the overlapping mesh
    // slots (t1=vertexArena, t2=hizTex) so switching back to mesh rebinds them.
    auto& tc = gState.meshPassCache[slot][tableIdx];
    if (tableWrapped) {
        tc.indirectAtlasCpuPtr = 0;
        tc.indirectAtlasRes = nullptr;
        tc.indirectLightmapCpuPtr = 0;
        tc.indirectLightmapRes = nullptr;
    }
    if (tc.secRes != gState.sectionBuffer.Get()) {
        D3D12_SHADER_RESOURCE_VIEW_DESC srv{};
        srv.Format = DXGI_FORMAT_UNKNOWN;
        srv.ViewDimension = D3D12_SRV_DIMENSION_BUFFER;
        srv.Shader4ComponentMapping = D3D12_DEFAULT_SHADER_4_COMPONENT_MAPPING;
        srv.Buffer.NumElements = static_cast<UINT>(gState.maxSections);
        srv.Buffer.StructureByteStride = sizeof(GpuSectionDesc);
        dev->CreateShaderResourceView(gState.sectionBuffer.Get(), &srv, descCpu(slot, baseOff + 0));
        tc.secRes = gState.sectionBuffer.Get();
    }
    if (atlasCpuPtr != 0 && (tc.indirectAtlasCpuPtr != atlasCpuPtr || tc.indirectAtlasRes != atlasRes)) {
        dev->CopyDescriptorsSimple(1, descCpu(slot, baseOff + 1), atlasView->cpuHandle,
            D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
        tc.indirectAtlasCpuPtr = tableWrapped ? 0 : atlasCpuPtr;
        tc.indirectAtlasRes = tableWrapped ? nullptr : atlasRes;
        tc.vertRes = nullptr;
    }
    if (lightmapCpuPtr != 0 && (tc.indirectLightmapCpuPtr != lightmapCpuPtr || tc.indirectLightmapRes != lightmapRes)) {
        dev->CopyDescriptorsSimple(1, descCpu(slot, baseOff + 2), lightmapView->cpuHandle,
            D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
        tc.indirectLightmapCpuPtr = tableWrapped ? 0 : lightmapCpuPtr;
        tc.indirectLightmapRes = tableWrapped ? nullptr : lightmapRes;
        tc.hizRes = nullptr;
        tc.hizMips = 0;
    }

    if (!ensureTerrainHeapBound(ctx)) return;

    list->SetGraphicsRootSignature(gState.univRootSig.Get());
    list->IASetPrimitiveTopology(D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST);

    if (width > 0 && height > 0) {
        D3D12_VIEWPORT vp{ 0.0f, 0.0f, static_cast<float>(width), static_cast<float>(height), 0.0f, 1.0f };
        D3D12_RECT sc{ 0, 0, width, height };
        if (!ctx->viewportCacheValid ||
            ctx->viewportCache.TopLeftX != vp.TopLeftX ||
            ctx->viewportCache.TopLeftY != vp.TopLeftY ||
            ctx->viewportCache.Width != vp.Width ||
            ctx->viewportCache.Height != vp.Height ||
            ctx->viewportCache.MinDepth != vp.MinDepth ||
            ctx->viewportCache.MaxDepth != vp.MaxDepth) {
            list->RSSetViewports(1, &vp);
            ctx->viewportCache = vp;
            ctx->viewportCacheValid = true;
        }
        if (!ctx->scissorCacheValid ||
            ctx->scissorCache.left != sc.left ||
            ctx->scissorCache.top != sc.top ||
            ctx->scissorCache.right != sc.right ||
            ctx->scissorCache.bottom != sc.bottom) {
            list->RSSetScissorRects(1, &sc);
            ctx->scissorCache = sc;
            ctx->scissorCacheValid = true;
        }
    }

    D3D12_VERTEX_BUFFER_VIEW vbv{};
    vbv.BufferLocation = gState.vertexArena->GetGPUVirtualAddress();
    vbv.SizeInBytes = static_cast<UINT>(static_cast<uint64_t>(gState.maxVertices) * gState.vertexStride);
    vbv.StrideInBytes = gState.vertexStride;
    list->IASetVertexBuffers(0, 1, &vbv);

    D3D12_INDEX_BUFFER_VIEW ibv{};
    ibv.BufferLocation = gState.indexBuffer->GetGPUVirtualAddress();
    ibv.SizeInBytes = static_cast<UINT>(static_cast<uint64_t>(kSharedIndexCount) * sizeof(uint32_t));
    ibv.Format = DXGI_FORMAT_R32_UINT;
    list->IASetIndexBuffer(&ibv);

    list->SetGraphicsRootConstantBufferView(1, frameCbvAddr);
    list->SetGraphicsRootDescriptorTable(2, descGpu(slot, baseOff + 0));

    for (int i = 0; i < passCount; ++i) {
        int pass = passes[i];
        if (pass != kPassSolid && pass != kPassCutout && pass != kPassTranslucent) continue;
        ID3D12PipelineState* pso = gState.gfxPso[pass][hasDepth ? 1 : 0][revZ][flipYIdx].Get();
        if (!pso) continue;
        ID3D12Resource* argBuf = gState.solidArgBuffer.Get();
        UINT maxArgs = gState.maxSolidArgs;
        UINT64 countOffset = 0u;
        if (pass == kPassCutout) {
            argBuf = gState.cutoutArgBuffer.Get();
            maxArgs = gState.maxCutoutArgs;
            countOffset = 4u;
        } else if (pass == kPassTranslucent) {
            argBuf = gState.translucentSortedArgBuffer.Get();
            maxArgs = gState.maxTranslucentArgs;
            countOffset = 8u;
        }
        if (!argBuf || maxArgs == 0u) continue;
        list->SetPipelineState(pso);
        list->ExecuteIndirect(gState.cmdSig.Get(), maxArgs, argBuf, 0,
            gState.countBuffer.Get(), countOffset);
    }

    // Wave 5B: invalidate only state mutated by the indirect pass (root sig, PSO,
    // root CBV/SRV tables, IA VB slot 0, IB). Preserve OM targets, VB slots 1..15,
    // and viewport/scissor/topology caches that match what we just bound.
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;
    for (int i = 0; i < 16; ++i) {
        ctx->rootCbvCacheValid[i] = false;
    }
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    ctx->srvCacheCount = 0;
    ctx->vbCacheValid[0] = false;
    ctx->ibCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST;
    ctx->topologyCacheValid = true;
}

void renderPass(CommandContext* ctx, int pass,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* /*samplerObj*/,
    bool hasDepth, bool /*flipY*/, int width, int height) {
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass || !atlasView || !lightmapView) return;
    if (pass != kPassSolid && pass != kPassCutout && pass != kPassTranslucent) return;
    std::lock_guard<std::mutex> lock(gState.mutex);
    const int passes[1] = { pass };
    const bool allowMesh = (pass != kPassTranslucent);
    recordRenderPassesLocked(ctx, passes, 1, atlasView, lightmapView, hasDepth, width, height, allowMesh);
}

void renderSolidAndCutout(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* /*samplerObj*/,
    bool hasDepth, bool /*flipY*/, int width, int height) {
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass || !atlasView || !lightmapView) return;
    std::lock_guard<std::mutex> lock(gState.mutex);
    static constexpr int kPasses[2] = { kPassSolid, kPassCutout };
    recordRenderPassesLocked(ctx, kPasses, 2, atlasView, lightmapView, hasDepth, width, height, true);
}

void renderTranslucent(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView, Dx12Object* /*samplerObj*/,
    bool hasDepth, bool /*flipY*/, int width, int height) {
    if (!ctx || !ctx->commandList || !ctx->listOpen || !ctx->inRenderPass || !atlasView || !lightmapView) return;
    if (gState.activeTranslucentSections.load(std::memory_order_acquire) <= 0) return;
    std::lock_guard<std::mutex> lock(gState.mutex);
    static constexpr int kPasses[1] = { kPassTranslucent };
    recordRenderPassesLocked(ctx, kPasses, 1, atlasView, lightmapView, hasDepth, width, height, false);
}

void renderOpaqueInScene(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView,
    bool hasDepth, bool flipY, int width, int height) {
    renderSolidAndCutout(ctx, atlasView, lightmapView, nullptr, hasDepth, flipY, width, height);
}

void renderTranslucentInScene(CommandContext* ctx,
    Dx12Object* atlasView, Dx12Object* lightmapView,
    bool hasDepth, bool flipY, int width, int height) {
    renderTranslucent(ctx, atlasView, lightmapView, nullptr, hasDepth, flipY, width, height);
}

int getArenaUsedVertices() {
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    return gState.usedVertices;
}

int getArenaCapacityVertices() {
    std::lock_guard<std::mutex> ulock(gState.uploadMutex);
    return gState.maxVertices;
}

int getActiveSectionCount() {
    return gState.activeSections.load(std::memory_order_acquire);
}

const std::string& getLastError() {
    return gState.lastError;
}

HiZPyramidInfo getHiZPyramidInfo() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    HiZPyramidInfo info{};
    if (!gState.ready.load(std::memory_order_acquire) || !gState.hizValid || !gState.hizTex
        || gState.hizWidth <= 0 || gState.hizHeight <= 0 || gState.hizMipCount == 0
        || gState.hizLastReverseZ == UINT32_MAX) {
        return info;
    }
    info.texture = gState.hizTex.Get();
    info.width = gState.hizWidth;
    info.height = gState.hizHeight;
    info.mipCount = static_cast<uint32_t>(gState.hizMipCount);
    info.reverseZ = (gState.hizLastReverseZ != 0u);
    info.valid = true;
    return info;
}

ActiveTargetInfo getActiveTargetInfo() {
    std::lock_guard<std::mutex> lock(gState.mutex);
    ActiveTargetInfo info{};
    if (!gState.ready.load(std::memory_order_acquire)) {
        return info;
    }
    info.vertexArena = gState.vertexArena.Get();
    info.sectionBuffer = gState.sectionBuffer.Get();
    info.vertexArenaBytes = static_cast<uint64_t>(gState.maxVertices) * gState.vertexStride;
    info.maxSections = static_cast<uint32_t>(gState.maxSections);
    info.vertexStride = gState.vertexStride;
    info.ready = (info.vertexArena != nullptr && info.sectionBuffer != nullptr);
    info.meshShaderActive = isMeshShaderActiveLocked();
    info.sharedArena = gState.sharedTerrain;
    info.univRootSig = gState.univRootSigActive;
    info.useBindlessHeap = gState.useBindlessHeap;
    return info;
}

void flushExternalCopies(CommandContext* ctx,
    const CopyBufferRegionOp* copyOps, size_t copyCount,
    bool touchVerts, bool touchSecs,
    const ExternalSectionMeta* sectionMeta, size_t sectionMetaCount) {
    if (!ctx || !ctx->commandList) return;
    { std::string flushErr; flushPendingEndRenderPass(ctx, flushErr); }
    std::lock_guard<std::mutex> lock(gState.mutex);
    if (!gState.ready.load(std::memory_order_acquire)) return;

    syncCommandListGeneration(ctx);
    ensureIndexBufferReadyLocked(ctx);

    if (copyCount > 0 && copyOps) {
        ID3D12GraphicsCommandList* list = ctx->commandList;
        D3D12_RESOURCE_BARRIER barriers[2];
        UINT bCount = 0;
        auto pushTransition = [&](ID3D12Resource* res, D3D12_RESOURCE_STATES& cur, D3D12_RESOURCE_STATES dst) {
            if (!res || cur == dst) return;
            D3D12_RESOURCE_BARRIER& b = barriers[bCount++];
            b = {};
            b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b.Transition.pResource = res;
            b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b.Transition.StateBefore = cur;
            b.Transition.StateAfter = dst;
            cur = dst;
        };

        if (touchVerts) pushTransition(gState.vertexArena.Get(), gState.vertexState, D3D12_RESOURCE_STATE_COPY_DEST);
        if (touchSecs) pushTransition(gState.sectionBuffer.Get(), gState.sectionState, D3D12_RESOURCE_STATE_COPY_DEST);
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
            bCount = 0;
        }

        for (size_t i = 0; i < copyCount; ++i) {
            const CopyBufferRegionOp& c = copyOps[i];
            if (!c.dst || !c.src || c.size == 0) continue;
            list->CopyBufferRegion(c.dst, c.dstOffset, c.src, c.srcOffset, c.size);
        }

        if (touchVerts) {
            D3D12_RESOURCE_STATES dstVertState = isMeshShaderActiveLocked()
                ? D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
                : D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER;
            pushTransition(gState.vertexArena.Get(), gState.vertexState, dstVertState);
        }
        if (touchSecs) {
            pushTransition(gState.sectionBuffer.Get(), gState.sectionState,
                D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
        }
        if (bCount > 0) {
            list->ResourceBarrier(bCount, barriers);
        }
    }

    if (sectionMetaCount > 0 && sectionMeta) {
        int activeTransSnapshot = 0;
        {
            std::lock_guard<std::mutex> ulock(gState.uploadMutex);
            for (size_t i = 0; i < sectionMetaCount; ++i) {
                const ExternalSectionMeta& m = sectionMeta[i];
                if (m.sectionSlot >= static_cast<uint32_t>(gState.maxSections)) continue;
                uint8_t wasValid = gState.sectionValid[m.sectionSlot];
                uint8_t nowValid = m.valid ? 1u : 0u;
                if (wasValid != nowValid) {
                    gState.sectionValid[m.sectionSlot] = nowValid;
                    gState.activeSections.fetch_add(nowValid ? 1 : -1, std::memory_order_release);
                }
                uint8_t wasTrans = gState.sectionHasTranslucent[m.sectionSlot];
                uint8_t nowTrans = (nowValid && m.hasTranslucent) ? 1u : 0u;
                if (wasTrans != nowTrans) {
                    gState.sectionHasTranslucent[m.sectionSlot] = nowTrans;
                    gState.activeTranslucentSections.fetch_add(nowTrans ? 1 : -1, std::memory_order_release);
                }
            }
            activeTransSnapshot = gState.activeTranslucentSections.load(std::memory_order_relaxed);
        }
        if (touchSecs) {
            gState.flushedTranslucentSections = activeTransSnapshot;
        }
    }

    if (touchVerts || touchSecs) {
        ++gState.geometryRevision;
        gState.hizValid = false;
    }
}

}  // namespace dx12mc::gpu_terrain
