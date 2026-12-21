// SM 6.5 Amplification + Mesh + Pixel Shaders for GPU-driven D3D12 terrain.
// Compiled offline with Windows SDK dxc.exe into gpu_terrain_mesh_dxil.h so
// there is zero runtime dxcompiler.dll dependency.
//
// Binary layout matches dx12_gpu_terrain.h 100% verbatim:
//   - GpuPackedVertex16 (16 bytes, loaded as uint4 from StructuredBuffer<uint4>)
//   - GpuSectionDesc    (176 bytes)
//   - GpuFrameUniforms  (256 bytes)

#define MAX_QUADS_PER_MESHLET 64u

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

cbuffer PassCB : register(b1) {
    uint passFlag;  // 0 = solid, 1 = cutout
};

StructuredBuffer<GpuSectionDesc> gSections : register(t0);
StructuredBuffer<uint4> gVertexArena : register(t1);
Texture2D<float> gHiZ : register(t2);
Texture2D gAtlas : register(t3);
Texture2D gLightmap : register(t4);

SamplerState gAtlasSampler : register(s3);
SamplerState gLightmapSampler : register(s1);

static const uint kSecValid = 1u;
static const uint kSecHasSolid = 2u;
static const uint kSecHasCutout = 4u;

static const uint kFlagHizValid = 1u;
static const uint kFlagFlipY = 2u;
static const uint kFlagBucketCull = 4u;
static const uint kFlagEnableHiZ = 8u;
static const uint kFlagReverseZ = 16u;
static const uint kFlagRGSS = 32u;
static const uint kFlagChunkFadeIn = 64u;

// ---------------------------------------------------------------------------
// AS -> MS payload: 392 bytes (32 sections per AS warp, zero silent truncation!)
//   Each lane tests 1 section and compacts survivors via wave intrinsics.
//   Every surviving section dispatches its exact meshlet count (up to 65,535 * 64
//   = 4,194,240 quads per 32-section group) with zero cross-section overflow.
// ---------------------------------------------------------------------------
struct MeshPayload {
    uint secIdx[32];
    uint survivingMask[32];
    uint meshletEnd[32];  // cumulative inclusive meshlet count per surviving section
    uint survivingCount;
    uint passFlag;
};

groupshared MeshPayload sPayload;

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

    int mw = max(1, (int)hizWidth >> mip);
    int mh = max(1, (int)hizHeight >> mip);
    int pw = max(1, (int)hizWidth);
    int ph = max(1, (int)hizHeight);
    int x0 = min((int)((uint)clamp((int)floor(u0 * hizWidth), 0, pw - 1) >> (uint)mip), mw - 1);
    int x1 = min((int)((uint)clamp((int)floor(u1 * hizWidth), 0, pw - 1) >> (uint)mip), mw - 1);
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

[numthreads(32, 1, 1)]
void ASMain(uint tid : SV_GroupThreadID, uint3 groupId : SV_GroupID) {
    uint secIdx = groupId.x * 32u + tid;
    uint survivingMask = 0u;
    uint numMeshlets = 0u;

    if (secIdx < sectionCount) {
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

        uint flags = asuint(flagsRaw);
        if (visible && isOccludedHiZ(bMin, bMax, flags)) {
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
            numMeshlets = (totalQuads + (MAX_QUADS_PER_MESHLET - 1u)) >> 6u;
        }
    }

    bool alive = (numMeshlets > 0u);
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

    // Clamp to D3D12 DispatchMesh X-dimension limit (65,535 * 64 = 4.19M quads per 32 sections).
    uint dispatchCount = min(totalMeshlets, 65535u);
    DispatchMesh(dispatchCount, 1u, 1u, sPayload);
}

// ---------------------------------------------------------------------------
// Mesh Shader (up to 64 quads = 256 verts, 128 tris per threadgroup)
// ---------------------------------------------------------------------------
struct MSOut {
    float4 pos : SV_POSITION;
    float4 color : COLOR0;
    float2 uv0 : TEXCOORD0;
    float2 uv2 : TEXCOORD1;
    float viewDist : TEXCOORD2;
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

struct PrimAttr {
    bool cull : SV_CullPrimitive;
};

bool isBackfacingOrDegenerate(float4 c0, float4 c1, float4 c2) {
    // Guard against vertices on or behind the near plane (w <= 0).
    if (c0.w <= 0.0 || c1.w <= 0.0 || c2.w <= 0.0) {
        return false;
    }
    float2 p0 = c0.xy / c0.w;
    float2 p1 = c1.xy / c1.w;
    float2 p2 = c2.xy / c2.w;
    // Signed area in pre-flipY Y-up NDC: FrontCounterClockwise=TRUE (or FALSE after flipY)
    // means front-facing iff signed area > 0 in both modes.
    float area = (p1.x - p0.x) * (p2.y - p0.y) - (p1.y - p0.y) * (p2.x - p0.x);
    return area <= 0.0;
}

[numthreads(64, 1, 1)]
[outputtopology("triangle")]
void MSMain(
    uint tid : SV_GroupThreadID,
    uint gid : SV_GroupID,
    in payload MeshPayload pl,
    out vertices MSOut verts[256],
    out indices uint3 tris[128],
    out primitives PrimAttr prims[128])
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
    float4 preClip[4];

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
        preClip[i] = clipPos;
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
    pa0.cull = isBackfacingOrDegenerate(preClip[0], preClip[1], preClip[2]);
    prims[tDst + 0u] = pa0;

    PrimAttr pa1;
    pa1.cull = isBackfacingOrDegenerate(preClip[2], preClip[3], preClip[0]);
    prims[tDst + 1u] = pa1;
}

// ---------------------------------------------------------------------------
// Pixel Shader (matches dx12_gpu_terrain.cpp PS verbatim)
// ---------------------------------------------------------------------------
// Matches MC 26.2 terrain.fsh sampleNearest() to eliminate cutout foliage shimmer/flicker.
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

float4 shadeTerrain(MSOut i, bool isCutout) {
    uint flags = asuint(flagsRaw);
    float4 tex = ((flags & kFlagRGSS) != 0u)
        ? sampleRGSS(gAtlas, gAtlasSampler, i.uv0)
        : sampleNearest(gAtlas, gAtlasSampler, i.uv0);
    if (isCutout && (tex.a * i.color.a) < alphaCutoff) {
        discard;
    }
    float4 lm = gLightmap.Sample(gLightmapSampler, i.uv2);
    float4 col = tex * i.color * lm;
    if ((flags & kFlagChunkFadeIn) != 0u && i.fadeFactor < 1.0) {
        col.rgb = lerp(fogColor.rgb, col.rgb, saturate(i.fadeFactor));
    }
    if (fogEnd > fogStart && fogColor.a > 0.0) {
        float f = saturate((i.viewDist - fogStart) / (fogEnd - fogStart)) * fogColor.a;
        col.rgb = lerp(col.rgb, fogColor.rgb, f);
    }
    return col;
}

[earlydepthstencil]
float4 PSMainSolid(MSOut i) : SV_TARGET {
    return shadeTerrain(i, false);
}

float4 PSMainCutout(MSOut i) : SV_TARGET {
    return shadeTerrain(i, true);
}
