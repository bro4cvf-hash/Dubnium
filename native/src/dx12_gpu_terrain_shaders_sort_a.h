#pragma once

// Translucent bitonic sort compute shaders (single-dispatch fast path + multi-pass Init).

namespace dx12mc::gpu_terrain::detail {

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

}  // namespace dx12mc::gpu_terrain::detail
