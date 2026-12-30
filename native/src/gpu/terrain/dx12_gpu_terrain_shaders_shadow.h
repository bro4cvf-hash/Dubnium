#pragma once

// Shadow map HLSL shaders (frustum-only cull, Iris-distorted VS, cutout PS) for dx12_gpu_terrain.

namespace dx12mc::gpu_terrain::detail {

static const char* kShadowFrameCb = R"(
struct GpuSectionDesc {
    int secX; int secY; int secZ; uint flags;
    float localMinX; float localMinY; float localMinZ; uint solidBucketMask;
    float localMaxX; float localMaxY; float localMaxZ; uint cutoutBucketMask;
    uint solidBucketVertexStart[7]; uint solidBucketQuadCount[7];
    uint cutoutBucketVertexStart[7]; uint cutoutBucketQuadCount[7];
    uint translucentVertexStart; uint translucentQuadCount;
    uint _tPad0; uint _tPad1;
};
cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 frustumPlanes[6];
    int camSecX; int camSecY; int camSecZ; float camFracX;
    float camFracY; float camFracZ; float nearPlane; float farPlane;
    float hizWidth; float hizHeight; float invHizWidth; float invHizHeight;
    uint hizMipCount; uint sectionCount; uint maxSolidArgs; uint maxCutoutArgs;
    float4 fogColor; float fogStart; float fogEnd; float alphaCutoff; float flagsRaw;
};
StructuredBuffer<GpuSectionDesc> gSections : register(t0);
)";

static const char* kShadowCullCs = R"(
struct GpuTerrainDrawCmd {
    uint indexCountPerInstance; uint instanceCount;
    uint startIndexLocation; int baseVertexLocation; uint startInstanceLocation;
};
RWStructuredBuffer<GpuTerrainDrawCmd> gSolidArgs : register(u0);
RWStructuredBuffer<GpuTerrainDrawCmd> gCutoutArgs : register(u1);
RWByteAddressBuffer gCounts : register(u2);

groupshared uint sSolidCount, sSolidBase, sCutoutCount, sCutoutBase;

void collectRuns(uint mask, uint vStarts[7], uint qCounts[7],
    out uint rStart[7], out uint rQuads[7], out uint rCount) {
    rCount = 0u;
    bool hasRun = false; uint rs = 0u; uint rq = 0u;
    [unroll] for (uint b = 0u; b < 7u; ++b) {
        if ((mask & (1u << b)) == 0u) continue;
        uint qc = qCounts[b]; if (qc == 0u) continue;
        uint vs = vStarts[b];
        if (hasRun && (rs + rq * 4u) == vs) { rq += qc; }
        else {
            if (hasRun && rCount < 7u) { rStart[rCount] = rs; rQuads[rCount] = rq; ++rCount; }
            hasRun = true; rs = vs; rq = qc;
        }
    }
    if (hasRun && rCount < 7u) { rStart[rCount] = rs; rQuads[rCount] = rq; ++rCount; }
}

[numthreads(64, 1, 1)]
void main(uint3 dtid : SV_DispatchThreadID, uint gtid : SV_GroupIndex) {
    if (gtid == 0u) { sSolidCount = 0u; sCutoutCount = 0u; }
    GroupMemoryBarrierWithGroupSync();
    uint idx = dtid.x;
    uint sStart[7] = {0,0,0,0,0,0,0}, sQuads[7] = {0,0,0,0,0,0,0}, sCnt = 0u;
    uint cStart[7] = {0,0,0,0,0,0,0}, cQuads[7] = {0,0,0,0,0,0,0}, cCnt = 0u;
    if (idx < sectionCount) {
        GpuSectionDesc sec = gSections[idx];
        bool vis = (sec.flags & 1u) != 0u;
        if (vis) {
            float3 base = float3(sec.secX - camSecX, sec.secY - camSecY, sec.secZ - camSecZ) * 16.0
                - float3(camFracX, camFracY, camFracZ);
            float3 bMin = base + float3(sec.localMinX, sec.localMinY, sec.localMinZ);
            float3 bMax = base + float3(sec.localMaxX, sec.localMaxY, sec.localMaxZ);
            [unroll] for (uint i = 0u; i < 6u; ++i) {
                float4 pl = frustumPlanes[i];
                float3 pv = float3(pl.x >= 0.0 ? bMax.x : bMin.x,
                                   pl.y >= 0.0 ? bMax.y : bMin.y,
                                   pl.z >= 0.0 ? bMax.z : bMin.z);
                if (dot(pl.xyz, pv) + pl.w < 0.0) vis = false;
            }
        }
        if (vis) {
            if ((sec.flags & 2u) != 0u && sec.solidBucketMask != 0u)
                collectRuns(sec.solidBucketMask, sec.solidBucketVertexStart, sec.solidBucketQuadCount, sStart, sQuads, sCnt);
            if ((sec.flags & 4u) != 0u && sec.cutoutBucketMask != 0u)
                collectRuns(sec.cutoutBucketMask, sec.cutoutBucketVertexStart, sec.cutoutBucketQuadCount, cStart, cQuads, cCnt);
        }
    }
    uint sOff = 0u, cOff = 0u;
    if (sCnt > 0u) InterlockedAdd(sSolidCount, sCnt, sOff);
    if (cCnt > 0u) InterlockedAdd(sCutoutCount, cCnt, cOff);
    GroupMemoryBarrierWithGroupSync();
    if (gtid == 0u) {
        if (sSolidCount > 0u) gCounts.InterlockedAdd(0u, sSolidCount, sSolidBase);
        if (sCutoutCount > 0u) gCounts.InterlockedAdd(4u, sCutoutCount, sCutoutBase);
    }
    GroupMemoryBarrierWithGroupSync();
    for (uint i = 0u; i < sCnt; ++i) {
        uint dst = sSolidBase + sOff + i;
        if (dst < maxSolidArgs) {
            GpuTerrainDrawCmd cmd = { sQuads[i] * 6u, 1u, 0u, (int)sStart[i], idx };
            gSolidArgs[dst] = cmd;
        }
    }
    for (uint i = 0u; i < cCnt; ++i) {
        uint dst = sCutoutBase + cOff + i;
        if (dst < maxCutoutArgs) {
            GpuTerrainDrawCmd cmd = { cQuads[i] * 6u, 1u, 0u, (int)cStart[i], idx };
            gCutoutArgs[dst] = cmd;
        }
    }
}
)";

static const char* kShadowVsCommon = R"(
cbuffer ShadowDistortCB : register(b1) {
    uint distortMode;
    float distortBias;
    float zScale;
    uint _pad0;
};
struct ShadowVSOut { float4 pos : SV_POSITION; float2 uv0 : TEXCOORD0; };
float4 projectShadow(float3 relPos) {
    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    if (distortMode != 0u) {
        float d = (distortMode == 2u)
            ? pow(pow(abs(clipPos.x), 4.0) + pow(abs(clipPos.y), 4.0), 0.25)
            : length(clipPos.xy);
        float factor = max(d * distortBias + (1.0 - distortBias), 1e-4);
        clipPos.xy /= factor;
    }
    clipPos.y = -clipPos.y;
    clipPos.z *= zScale;
    clipPos.z = clipPos.z * 0.5 + 0.5 * clipPos.w;
    return clipPos;
}
)";

static const char* kShadowVs16 = R"(
ShadowVSOut main(uint4 raw : POSITION, uint sectionIdx : SECTION_IDX) {
    ShadowVSOut o;
    GpuSectionDesc sec = gSections[sectionIdx];
    float3 lp = float3(raw.x & 0xFFFFu, (raw.x >> 16) & 0xFFFFu, raw.y & 0xFFFFu) * (1.0 / 1024.0) - 16.0;
    float3 rp = float3(sec.secX - camSecX, sec.secY - camSecY, sec.secZ - camSecZ) * 16.0
        - float3(camFracX, camFracY, camFracZ) + lp;
    o.pos = projectShadow(rp);
    o.uv0 = float2(raw.w & 0xFFFFu, (raw.w >> 16) & 0xFFFFu) * (1.0 / 65535.0);
    return o;
}
)";

static const char* kShadowVs20 = R"(
ShadowVSOut main(uint3 raw0 : TEXCOORD0, float2 uv : TEXCOORD1, uint sectionIdx : SECTION_IDX) {
    ShadowVSOut o;
    GpuSectionDesc sec = gSections[sectionIdx];
    float3 lp = float3(raw0.x & 0xFFFFu, (raw0.x >> 16) & 0xFFFFu, raw0.y & 0xFFFFu) * (1.0 / 1024.0) - 16.0;
    float3 rp = float3(sec.secX - camSecX, sec.secY - camSecY, sec.secZ - camSecZ) * 16.0
        - float3(camFracX, camFracY, camFracZ) + lp;
    o.pos = projectShadow(rp);
    o.uv0 = uv;
    return o;
}
)";

static const char* kShadowCutoutPs = R"(
Texture2D gAtlas : register(t1);
SamplerState gPointClamp : register(s0);
struct ShadowVSOut { float4 pos : SV_POSITION; float2 uv0 : TEXCOORD0; };
void main(ShadowVSOut i) {
    if (gAtlas.Sample(gPointClamp, i.uv0).a < 0.1) discard;
}
)";

}  // namespace dx12mc::gpu_terrain::detail
