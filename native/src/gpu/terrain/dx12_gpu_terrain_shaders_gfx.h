#pragma once

// Graphics VS/PS shaders shared by 16B and 20B terrain vertex modes.

namespace dx12mc::gpu_terrain::detail {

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
VSOut main(uint4 raw : POSITION, uint sectionIdx : SECTION_IDX) {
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
VSOut main(uint3 raw0 : TEXCOORD0, float2 uv : TEXCOORD1, uint sectionIdx : SECTION_IDX) {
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

}  // namespace dx12mc::gpu_terrain::detail
