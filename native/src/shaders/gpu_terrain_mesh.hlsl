// SM 6.5 Amplification + Mesh + Pixel Shaders for GPU-driven D3D12 terrain.
// Compiled offline with Windows SDK dxc.exe into gpu_terrain_mesh_dxil.h so
// there is zero runtime dxcompiler.dll dependency.

#include "gpu_terrain_mesh_common.hlsli"

groupshared MeshPayload sPayload;

[numthreads(32, 1, 1)]
void ASMain(uint tid : SV_GroupThreadID, uint3 groupId : SV_GroupID) {
    uint passFlag = passRaw & 3u;
    uint phase = (passRaw >> 2) & 3u;
    bool recordVis = ((passRaw >> 4) & 1u) != 0u;
    bool isPhase1 = (phase == 1u);
    bool isPhase2 = (phase == 2u);

    uint secIdx = groupId.x * 32u + tid;
    uint survivingMask = 0u;
    uint numMeshlets = 0u;

    uint flags = asuint(flagsRaw);
    bool testSection = (secIdx < sectionCount);
    if (testSection && (flags & kFlagGraphCull) != 0u) {
        uint graphWord = gGraphVis[groupId.x];
        testSection = (graphWord & (1u << tid)) != 0u;
    }
    if (isPhase1 || isPhase2) {
        uint prevWord = gPrevVis[groupId.x];
        bool wasVis = (prevWord & (1u << tid)) != 0u;
        testSection = testSection && (isPhase1 ? wasVis : !wasVis);
    }

    if (testSection) {
        GpuSectionDesc sec = gSections[secIdx];
        uint passNeededFlag = (passFlag == 0u) ? kSecHasSolid : kSecHasCutout;
        uint bucketMask = (passFlag == 0u) ? sec.solidBucketMask : sec.cutoutBucketMask;

        bool visible = ((sec.flags & kSecValid) != 0u)
            && ((sec.flags & passNeededFlag) != 0u)
            && (bucketMask != 0u);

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

        if (visible && isOccludedFog(bMin, bMax, flags)) {
            visible = false;
        }

        if (visible && !isPhase1 && isOccludedHiZ(bMin, bMax, flags)) {
            visible = false;
        }

        if (visible) {
            bool doBucketCull = (flags & kFlagBucketCull) != 0u;
            uint totalQuads = 0u;
            [unroll]
            for (uint b = 0u; b < 7u; ++b) {
                if ((bucketMask & (1u << b)) == 0u) continue;
                uint qCount = (passFlag == 0u) ? sec.solidBucketQuadCount[b] : sec.cutoutBucketQuadCount[b];
                if (qCount == 0u) continue;
                if (!bucketVisible(b, bMin, bMax, doBucketCull)) continue;

                survivingMask |= (1u << b);
                totalQuads += qCount;
            }
            numMeshlets = (totalQuads + (MAX_QUADS_PER_MESHLET - 1u)) >> 5u;
        }
    }

    bool alive = (numMeshlets > 0u);
    uint ballot = WaveActiveBallot(alive).x;
    if (recordVis && passFlag == 0u && tid == 0u) {
        if (isPhase2) {
            if (ballot != 0u) {
                gCurVis[groupId.x] |= ballot;
            }
        } else {
            // phase 0 or phase 1: exact overwrite, no clear needed
            gCurVis[groupId.x] = ballot;
        }
    }

    uint outSlot = WavePrefixCountBits(alive);
    uint survivingCount = WaveActiveCountBits(alive);
    uint meshletPrefix = WavePrefixSum(numMeshlets);
    uint totalMeshlets = WaveActiveSum(numMeshlets);

    if (alive) {
        sPayload.secIdx[outSlot] = secIdx;
        sPayload.survivingMask[outSlot] = survivingMask;
        sPayload.meshletEnd[outSlot] = meshletPrefix + numMeshlets;
    }
    if (tid == 0u) {
        sPayload.survivingCount = survivingCount;
        sPayload.passFlag = passFlag & 3u;
    }
    GroupMemoryBarrierWithGroupSync();

    // Clamp to D3D12 DispatchMesh X-dimension limit (65,535 * 32 = 2.09M quads per 32 sections).
    uint dispatchCount = min(totalMeshlets, 65535u);
    DispatchMesh(dispatchCount, 1u, 1u, sPayload);
}

// ---------------------------------------------------------------------------
// Mesh Shader (up to 32 quads = 128 verts, 64 tris per threadgroup)
// ---------------------------------------------------------------------------
float4 unpackColor(uint c) {
    return float4(
        (c & 0xFFu) * (1.0 / 255.0),
        ((c >> 8) & 0xFFu) * (1.0 / 255.0),
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

struct PrimAttr {
    bool cull : SV_CullPrimitive;
};

bool isBackfacingOrDegenerate(float2 p0, float2 p1, float2 p2, bool anyBehind) {
    // Guard against vertices on or behind the near plane (w <= 0).
    if (anyBehind) {
        return false;
    }
    // Signed area in pre-flipY Y-up NDC: FrontCounterClockwise=TRUE (or FALSE after flipY)
    // means front-facing iff signed area > 0 in both modes.
    float area = (p1.x - p0.x) * (p2.y - p0.y) - (p1.y - p0.y) * (p2.x - p0.x);
    return area <= 0.0;
}

[numthreads(32, 1, 1)]
[outputtopology("triangle")]
void MSMain(
    uint tid : SV_GroupThreadID,
    uint gid : SV_GroupID,
    in payload MeshPayload pl,
    out vertices MSOut verts[128],
    out indices uint3 tris[64],
    out primitives PrimAttr prims[64])
{
    uint survivingCount = pl.survivingCount;
    // 5-step branchless binary search over pl.meshletEnd[0..survivingCount-1]
    uint lo = 0u;
    uint hi = (survivingCount > 0u) ? (survivingCount - 1u) : 0u;
    [unroll]
    for (uint s = 0u; s < 5u; ++s) {
        uint mid = (lo + hi) >> 1u;
        bool goRight = (gid >= pl.meshletEnd[mid]);
        lo = goRight ? (mid + 1u) : lo;
        hi = goRight ? hi : mid;
    }
    uint slot = lo;
    bool validSlot = (survivingCount > 0u) && (gid < pl.meshletEnd[slot]);

    uint quadCount = 0u;
    uint vSrc = 0u;
    GpuSectionDesc sec = (GpuSectionDesc)0;

    if (validSlot) {
        uint meshletStart = (slot == 0u) ? 0u : pl.meshletEnd[slot - 1u];
        uint localMeshlet = gid - meshletStart;

        uint secIdx = pl.secIdx[slot];
        uint survivingMask = pl.survivingMask[slot];
        bool isCutout = (pl.passFlag != 0u);

        sec = gSections[secIdx];

        // Branchless unrolled bucket lookup + exact totalQuads computation across surviving buckets.
        uint quadBase = localMeshlet * MAX_QUADS_PER_MESHLET;
        uint targetQuad = quadBase + tid;
        uint acc = 0u;
        bool found = false;
        [unroll]
        for (uint b = 0u; b < 7u; ++b) {
            bool inMask = (survivingMask & (1u << b)) != 0u;
            uint qc = inMask ? (isCutout ? sec.cutoutBucketQuadCount[b] : sec.solidBucketQuadCount[b]) : 0u;
            uint nextAcc = acc + qc;
            bool hit = !found && inMask && (targetQuad < nextAcc);
            if (hit) {
                uint vBase = isCutout ? sec.cutoutBucketVertexStart[b] : sec.solidBucketVertexStart[b];
                vSrc = vBase + (targetQuad - acc) * 4u;
                found = true;
            }
            acc = nextAcc;
        }

        uint totalQuads = acc;
        quadCount = (quadBase < totalQuads)
            ? min(MAX_QUADS_PER_MESHLET, totalQuads - quadBase)
            : 0u;
    }

    SetMeshOutputCounts(quadCount * 4u, quadCount * 2u);

    if (tid >= quadCount) return;

    float3 secOrigin = float3(sec.secX - camSecX, sec.secY - camSecY, sec.secZ - camSecZ) * 16.0
        - float3(camFracX, camFracY, camFracZ);
    uint flags = asuint(flagsRaw);
    bool flipY = (flags & kFlagFlipY) != 0u;
    float fadeFactor = ((flags & kFlagChunkFadeIn) != 0u) ? saturate(asfloat(sec._tPad0)) : 1.0;

    uint vDst = tid * 4u;
    float2 ndc[4];
    uint behindMask = 0u;

    [unroll]
    for (uint i = 0u; i < 4u; ++i) {
        uint4 raw = gVertexArena[vSrc + i];
        uint px = raw.x & 0xFFFFu;
        uint py = (raw.x >> 16) & 0xFFFFu;
        uint pz = raw.y & 0xFFFFu;
        uint light = (raw.y >> 16) & 0xFFFFu;

        float3 localPos = float3(px, py, pz) * (1.0 / 1024.0) - 16.0;
        float3 relPos = secOrigin + localPos;

        float4 clipPos = mul(float4(relPos, 1.0), viewProj);
        if (clipPos.w <= 0.0) {
            behindMask |= (1u << i);
            ndc[i] = float2(0.0, 0.0);
        } else {
            ndc[i] = clipPos.xy * (1.0 / clipPos.w);
        }
        if (flipY) {
            clipPos.y = -clipPos.y;
        }

        MSOut o;
        o.pos = clipPos;
        o.color = unpackColor(raw.z);
        o.uv0 = float2(raw.w & 0xFFFFu, (raw.w >> 16) & 0xFFFFu) * (1.0 / 65535.0);
        float2 lm = float2(light & 0xFFu, (light >> 8) & 0xFFu);
        o.uv2 = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
        o.viewDist = length(relPos);
        o.fadeFactor = fadeFactor;
        verts[vDst + i] = o;
    }

    uint tDst = tid * 2u;
    tris[tDst + 0u] = uint3(vDst + 0u, vDst + 1u, vDst + 2u);
    tris[tDst + 1u] = uint3(vDst + 2u, vDst + 3u, vDst + 0u);

    PrimAttr pa0;
    pa0.cull = isBackfacingOrDegenerate(ndc[0], ndc[1], ndc[2], (behindMask & 0x7u) != 0u);
    prims[tDst + 0u] = pa0;

    PrimAttr pa1;
    pa1.cull = isBackfacingOrDegenerate(ndc[2], ndc[3], ndc[0], (behindMask & 0xDu) != 0u);
    prims[tDst + 1u] = pa1;
}

#include "gpu_terrain_mesh_ps.hlsli"

[earlydepthstencil]
float4 PSMainSolid(MSOut i) : SV_TARGET {
    return shadeTerrain(i, false);
}

float4 PSMainCutout(MSOut i) : SV_TARGET {
    return shadeTerrain(i, true);
}
