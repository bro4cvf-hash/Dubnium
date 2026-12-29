#pragma once

// Embedded slim vs_5_1 / ps_5_1 HLSL shader for dx12_gpu_block_entities.

namespace dx12mc::gpu_be {

inline const char* kBeGfxShaderSrc = R"(
#ifndef BE_SKIN_TEX_SLOTS
#define BE_SKIN_TEX_SLOTS 4096
#endif

struct GpuBeInstance {
    float tx, ty, tz;
    uint tintColor;
    uint lightSkinFlags;
    uint basisAndMesh;
    uint spriteAndIdx;
    uint biasBucket;
};

struct GpuBeBasis {
    float4 r0;
    float4 r1;
    float4 r2;
};

struct GpuBeMeshDesc {
    uint baseIndex;
    uint indexCount;
    int baseVertex;
    uint flags;
};

struct GpuEntityVertexPull {
    float px, py, pz;
    float u, v;
    uint packedNormal;
    uint _r0, _r1;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 frustumPlanes[6];
    float4 lightDir0;
    float4 lightDir1;
    float4 fogColor;
    float fogStart;
    float fogEnd;
    float alphaCutoff;
    uint flags;
    int camBlockX;
    int camBlockY;
    int camBlockZ;
    float camFracX;
    float camFracY;
    float camFracZ;
    float maxDistSq;
    uint sectionCount;
};

cbuffer DrawConst : register(b1) {
    uint instOffset;
    float secDx;
    float secDy;
    float secDz;
    uint uniformSkin;
};

StructuredBuffer<GpuBeInstance> gInstances : register(t0, space0);
StructuredBuffer<GpuBeBasis> gBases : register(t1, space0);
StructuredBuffer<GpuBeMeshDesc> gMeshes : register(t2, space0);
StructuredBuffer<float4> gSprites : register(t3, space0);
StructuredBuffer<GpuEntityVertexPull> gVertexArena : register(t4, space0);
StructuredBuffer<uint> gIndexArena : register(t5, space0);
Texture2D gLightmap : register(t6, space0);
Texture2D gSkinTex[BE_SKIN_TEX_SLOTS] : register(t0, space1);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);

static const uint kFrameFlipY     = 1u;
static const uint kFrameReverseZ  = 2u;
static const uint kFrameEnableFog = 4u;

static const uint kInstCutout         = 1u << 28;
static const uint kInstEmissive       = 1u << 29;
static const uint kInstSpriteUv       = 1u << 30;
static const uint kInstShulkerLidBias = 1u << 31;

struct VSOut {
    float4 pos       : SV_POSITION;
    float4 tint      : COLOR0;
    float2 uv        : TEXCOORD0;
    float2 lmUv      : TEXCOORD1;
    float  fogFactor : TEXCOORD2;
    float  entityLit : TEXCOORD3;
    nointerpolation uint skinIndex : TEXCOORD4;
    nointerpolation uint instFlags : TEXCOORD5;
};

float4 unpackTintArgb8(uint c) {
    return float4(
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

float3 unpackSnorm8Normal(uint p) {
    int nx = (int)(p << 24) >> 24;
    int ny = (int)(p << 16) >> 24;
    int nz = (int)(p <<  8) >> 24;
    return float3(
        max(-1.0, (float)nx * (1.0 / 127.0)),
        max(-1.0, (float)ny * (1.0 / 127.0)),
        max(-1.0, (float)nz * (1.0 / 127.0))
    );
}

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    GpuBeInstance inst = gInstances[instOffset + iid];
    uint instIdxCount = (inst.spriteAndIdx >> 16) & 0xFFFFu;
    if (vid >= instIdxCount) {
        float nanVal = asfloat(0x7fc00000u);
        VSOut o;
        o.pos = float4(nanVal, nanVal, nanVal, 1.0);
        o.tint = float4(0.0, 0.0, 0.0, 0.0);
        o.uv = float2(0.0, 0.0);
        o.lmUv = float2(0.0, 0.0);
        o.fogFactor = 0.0;
        o.entityLit = 0.0;
        o.skinIndex = 0u;
        o.instFlags = 0u;
        return o;
    }

    uint basisId = inst.basisAndMesh & 0xFFFFu;
    uint meshId = (inst.basisAndMesh >> 16) & 0xFFFFu;
    uint spriteId = inst.spriteAndIdx & 0xFFFFu;
    uint lsf = inst.lightSkinFlags;

    GpuBeBasis basis = gBases[basisId];
    GpuBeMeshDesc mesh = gMeshes[meshId];
    uint localIdx = gIndexArena[mesh.baseIndex + vid];
    GpuEntityVertexPull v = gVertexArena[(uint)(mesh.baseVertex + (int)localIdx)];

    float3 lp = float3(v.px, v.py, v.pz);
    float3 ln = unpackSnorm8Normal(v.packedNormal);
    float3 t = float3(inst.tx + secDx, inst.ty + secDy, inst.tz + secDz);
    float3 relPos = float3(
        dot(basis.r0.xyz, lp) + t.x,
        dot(basis.r1.xyz, lp) + t.y,
        dot(basis.r2.xyz, lp) + t.z
    );

    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    uint biasBucket = inst.biasBucket & 0x7Fu;
    if ((lsf & kInstShulkerLidBias) != 0u && biasBucket == 0u) {
        biasBucket = 16u;
    }
    if (biasBucket != 0u) {
        float bias = (float)biasBucket * 2.0e-6;
        if ((flags & kFrameReverseZ) != 0u) {
            clipPos.z *= (1.0 - bias);
        } else {
            clipPos.z = min(clipPos.z * (1.0 + bias), clipPos.w);
        }
    }
    if ((flags & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float3 wn = float3(
        dot(basis.r0.xyz, ln),
        dot(basis.r1.xyz, ln),
        dot(basis.r2.xyz, ln)
    );
    float wnLenSq = dot(wn, wn);
    wn = (wnLenSq > 1e-8) ? (wn * rsqrt(wnLenSq)) : float3(0.0, 1.0, 0.0);

    float entityLight = 1.0;
    if ((lsf & kInstEmissive) == 0u) {
        float l0 = max(0.0, dot(wn, lightDir0.xyz));
        float l1 = max(0.0, dot(wn, lightDir1.xyz));
        entityLight = min(1.0, (l0 + l1) * 0.6 + 0.4);
    }

    float2 lm = float2(lsf & 0xFFu, (lsf >> 8) & 0xFFu);
    float2 uv = float2(v.u, v.v);
    if ((lsf & kInstSpriteUv) != 0u) {
        float4 sp = gSprites[spriteId];
        uv = lerp(sp.xy, sp.zw, uv);
    }

    float fogFactor = 0.0;
    if ((flags & kFrameEnableFog) != 0u && fogEnd > fogStart && fogColor.a > 0.0) {
        fogFactor = saturate((length(relPos) - fogStart) / (fogEnd - fogStart)) * fogColor.a;
    }

    uint rawSkin = (lsf >> 16) & 0xFFFu;
    VSOut o;
    o.pos = clipPos;
    o.tint = unpackTintArgb8(inst.tintColor);
    o.uv = uv;
    o.lmUv = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.fogFactor = fogFactor;
    o.entityLit = entityLight;
    o.skinIndex = min(rawSkin, (uint)(BE_SKIN_TEX_SLOTS - 1));
    o.instFlags = lsf;
    return o;
}

float4 shadeBeColor(float4 col, VSOut i) {
    if ((i.instFlags & kInstEmissive) == 0u) {
        float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
        col.rgb *= lm * i.entityLit;
    }
    col.rgb = lerp(col.rgb, fogColor.rgb, i.fogFactor);
    return col;
}

float4 sampleBePoint(uint skinIdx, float2 uv) {
    if (uniformSkin != 0xFFFFFFFFu) {
        uint uIdx = min(uniformSkin, (uint)(BE_SKIN_TEX_SLOTS - 1));
        return gSkinTex[uIdx].SampleLevel(gPointSampler, uv, 0.0);
    }
    return gSkinTex[NonUniformResourceIndex(skinIdx)].SampleLevel(gPointSampler, uv, 0.0);
}

float4 PSMainOpaque(VSOut i) : SV_TARGET {
    float4 tex = sampleBePoint(i.skinIndex, i.uv);
    return shadeBeColor(tex * i.tint, i);
}

float4 PSMainCutout(VSOut i) : SV_TARGET {
    float4 tex = sampleBePoint(i.skinIndex, i.uv);
    float4 col = tex * i.tint;
    if ((i.instFlags & kInstCutout) != 0u && col.a < alphaCutoff) {
        discard;
    }
    return shadeBeColor(col, i);
}
)";

}  // namespace dx12mc::gpu_be
