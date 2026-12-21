#pragma once

// Hi-Z pyramid compute shader (Pass 2 single-group LDS reduction mips 6..13).

namespace dx12mc::gpu_terrain::detail {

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

}  // namespace dx12mc::gpu_terrain::detail
