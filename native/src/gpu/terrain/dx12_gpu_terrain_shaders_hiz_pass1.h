#pragma once

// Hi-Z pyramid compute shaders (Pass 1 LDS reduction + >4K single-mip fallback).

namespace dx12mc::gpu_terrain::detail {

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

}  // namespace dx12mc::gpu_terrain::detail
