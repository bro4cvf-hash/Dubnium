#pragma once

// Translucent bitonic sort compute shaders (multi-pass Step, LocalMerge, Scatter).

namespace dx12mc::gpu_terrain::detail {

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

}  // namespace dx12mc::gpu_terrain::detail
