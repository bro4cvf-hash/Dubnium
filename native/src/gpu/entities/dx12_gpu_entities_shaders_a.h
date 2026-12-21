#pragma once

// Embedded HLSL entity shader (vs_5_1 / ps_5_1) for dx12_gpu_entities.

namespace dx12mc::gpu_entities {

// ---------------------------------------------------------------------------
// HLSL Shaders (vs_5_1 / ps_5_1 via D3DCompile)
// ---------------------------------------------------------------------------

inline const char* kEntityShaderSrc = R"(
#ifndef ENTITY_SKIN_TEX_SLOTS
#define ENTITY_SKIN_TEX_SLOTS 4096
#endif
struct GpuEntityPartInstance {
    float4 m0;
    float4 m1;
    float4 m2;
    uint tintColor;
    uint lightOverlay;
    uint skinIndex;
    uint flags;
    uint baseIndex;
    uint indexCount;
    int baseVertex;
    float uvU0;
    float uvV0;
    float uvU1;
    float uvV1;
    uint entityBiasBucket;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 lightDir0;
    float4 lightDir1;
    float4 fogColor;
    float fogStart;
    float fogEnd;
    float alphaCutoff;
    float flagsRaw;
    float4 entityGlintRow0; // (m00, m01, tx, glintAlpha) for entity_glint
    float4 entityGlintRow1; // (m10, m11, ty, 0)
    float4 armorGlintRow0;  // (m00, m01, tx, glintAlpha) for armor_entity_glint
    float4 armorGlintRow1;  // (m10, m11, ty, 0)
};

cbuffer DrawConst : register(b1) {
    uint instanceIdx;
};

struct GpuEntityVertexPull {
    float px;
    float py;
    float pz;
    float u;
    float v;
    uint packedNormal;
    uint _r0;
    uint _r1;
};

StructuredBuffer<GpuEntityPartInstance> gPartInstances : register(t0, space0);
Texture2D gLightmap : register(t1, space0);
StructuredBuffer<GpuEntityVertexPull> gVertexArena : register(t4, space0);
StructuredBuffer<uint> gIndexArena : register(t5, space0);
Texture2D gSkinTex[ENTITY_SKIN_TEX_SLOTS] : register(t0, space1);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);
SamplerState gWrapSampler   : register(s2);

static const uint kFrameFlipY     = 1u;
static const uint kFrameReverseZ  = 2u;
static const uint kFrameEnableFog = 4u;

static const uint kInstCutout   = 1u;
static const uint kInstEmissive = 4u;
static const uint kInstSpriteUv   = 16u;
static const uint kInstArmorGlint = 128u;

struct VSIn {
    float3 pos    : POSITION;
    float2 uv     : TEXCOORD0;
    float4 normal : NORMAL;
};

struct VSOut {
    float4 pos       : SV_POSITION;
    float4 tint      : COLOR0;
    float2 uv        : TEXCOORD0;
    float2 lmUv      : TEXCOORD1;
    float  fogFactor : TEXCOORD2;
    float  entityLit : TEXCOORD3;
    nointerpolation uint skinIndex : TEXCOORD4;
    nointerpolation uint flags     : TEXCOORD5;
    nointerpolation float4 ovOverlay : TEXCOORD6;
};

// MC 26.2 submit.tintedColor() is ARGB8 (0xAARRGGBB).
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

VSOut evalEntityVertex(GpuEntityPartInstance inst, float3 lp, float2 uv, float3 ln) {
    VSOut o;
    float3 relPos = float3(
        dot(inst.m0.xyz, lp) + inst.m0.w,
        dot(inst.m1.xyz, lp) + inst.m1.w,
        dot(inst.m2.xyz, lp) + inst.m2.w
    );

    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    uint biasBucket = inst.entityBiasBucket & 0x7Fu;
    if (biasBucket != 0u) {
        // Deterministic per-entity clip-Z tie-breaker (1..127 * 2e-6, max 0.0254%).
        // Shared across every layer of an entity (body, wool, armor, eyes, EQUAL glint)
        // to eliminate coplanar Z-fighting when overlapping identical-height mobs (e.g. sheep).
        float bias = (float)biasBucket * 2.0e-6;
        if ((asuint(flagsRaw) & kFrameReverseZ) != 0u) {
            clipPos.z *= (1.0 - bias);
        } else {
            clipPos.z = min(clipPos.z * (1.0 + bias), clipPos.w);
        }
    }
    if ((asuint(flagsRaw) & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float3 wn = float3(
        dot(inst.m0.xyz, ln),
        dot(inst.m1.xyz, ln),
        dot(inst.m2.xyz, ln)
    );
    float wnLenSq = dot(wn, wn);
    wn = (wnLenSq > 1e-8) ? (wn * rsqrt(wnLenSq)) : float3(0.0, 1.0, 0.0);

    float entityLight = 1.0;
    if ((inst.flags & kInstEmissive) == 0u) {
        // lightDir0/1 are pre-normalized on CPU in setFrameUniforms.
        float l0 = max(0.0, dot(wn, lightDir0.xyz));
        float l1 = max(0.0, dot(wn, lightDir1.xyz));
        entityLight = min(1.0, (l0 + l1) * 0.6 + 0.4);
    }

    uint lmU = inst.lightOverlay & 0xFFu;
    uint lmV = (inst.lightOverlay >> 8) & 0xFFu;
    float2 lm = float2(lmU, lmV);

    uint ovPack = (inst.lightOverlay >> 16) & 0xFFFFu;
    uint ovU = ovPack & 0xFFu;
    uint ovV = (ovPack >> 8) & 0xFFu;
    float4 ovOverlay = float4(0.0, 0.0, 0.0, 0.0);
    if (ovV < 8u && ovV > 0u) {
        ovOverlay = float4(1.0, 0.0, 0.0, 0.5);
    } else if (ovU > 0u) {
        ovOverlay = float4(1.0, 1.0, 1.0, saturate((float)ovU / 15.0));
    }

    float viewDist = length(relPos);
    uint fFlags = asuint(flagsRaw);
    float fogFactor = 0.0;
    if ((fFlags & kFrameEnableFog) != 0u && fogEnd > fogStart && fogColor.a > 0.0) {
        fogFactor = saturate((viewDist - fogStart) / (fogEnd - fogStart)) * fogColor.a;
    }

    o.pos = clipPos;
    o.tint = unpackTintArgb8(inst.tintColor);
    o.uv = ((inst.flags & kInstSpriteUv) != 0u)
        ? lerp(float2(inst.uvU0, inst.uvV0), float2(inst.uvU1, inst.uvV1), uv)
        : uv;
    o.lmUv = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.fogFactor = fogFactor;
    o.entityLit = entityLight;
    o.skinIndex = min(inst.skinIndex, (uint)(ENTITY_SKIN_TEX_SLOTS - 1));
    o.flags = inst.flags;
    o.ovOverlay = ovOverlay;
    return o;
}

VSOut VSMain(VSIn input) {
    GpuEntityPartInstance inst = gPartInstances[instanceIdx];
    return evalEntityVertex(inst, input.pos, input.uv, input.normal.xyz);
}

VSOut VSMainPull(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    GpuEntityPartInstance inst = gPartInstances[instanceIdx + iid];
    if (vid >= inst.indexCount) {
        // Emit quiet NaN position so any padded triangle is cleanly discarded with no w=0 clip artifacts.
        float nanVal = asfloat(0x7fc00000u);
        VSOut o;
        o.pos = float4(nanVal, nanVal, nanVal, 1.0);
        o.tint = float4(0.0, 0.0, 0.0, 0.0);
        o.uv = float2(0.0, 0.0);
        o.lmUv = float2(0.0, 0.0);
        o.fogFactor = 0.0;
        o.entityLit = 0.0;
        o.skinIndex = 0u;
        o.flags = 0u;
        o.ovOverlay = float4(0.0, 0.0, 0.0, 0.0);
        return o;
    }

    uint localIdx = gIndexArena[inst.baseIndex + vid];
    uint vIdx = (uint)(inst.baseVertex + (int)localIdx);
    GpuEntityVertexPull v = gVertexArena[vIdx];
    return evalEntityVertex(inst, float3(v.px, v.py, v.pz), float2(v.u, v.v),
        unpackSnorm8Normal(v.packedNormal));
}

float4 shadeEntityColor(float4 col, VSOut i) {
    // Hurt / flash overlay (precomputed per-instance in VS)
    col.rgb = lerp(col.rgb, i.ovOverlay.rgb, i.ovOverlay.a);

    if ((i.flags & kInstEmissive) == 0u) {
        float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
        col.rgb *= lm * i.entityLit;
    }

    col.rgb = lerp(col.rgb, fogColor.rgb, i.fogFactor);
    return col;
}

float4 sampleEntityPoint(uint skinIdx, float2 uv) {
    uint texW = 0, texH = 0;
    gSkinTex[NonUniformResourceIndex(skinIdx)].GetDimensions(texW, texH);
    if (texW == 0u || texH == 0u) return float4(1, 0, 1, 1);
    int2 coord = int2(floor(uv * float2(texW, texH)));
    coord = clamp(coord, int2(0, 0), int2(int(texW) - 1, int(texH) - 1));
    return gSkinTex[NonUniformResourceIndex(skinIdx)].Load(int3(coord, 0));
}

float4 PSMainOpaque(VSOut i) : SV_TARGET {
    float4 tex = sampleEntityPoint(i.skinIndex, i.uv);
    return shadeEntityColor(tex * i.tint, i);
}

float4 PSMainCutout(VSOut i) : SV_TARGET {
    float4 tex = sampleEntityPoint(i.skinIndex, i.uv);
    float4 col = tex * i.tint;

    if ((i.flags & kInstCutout) != 0u && col.a < alphaCutoff) {
        discard;
    }

    return shadeEntityColor(col, i);
}

float4 PSGlintMain(VSOut i) : SV_TARGET {
    bool isArmor = (i.flags & kInstArmorGlint) != 0u;
    float4 r0 = isArmor ? armorGlintRow0 : entityGlintRow0;
    float4 r1 = isArmor ? armorGlintRow1 : entityGlintRow1;
    float2 gUv;
    float gAlpha = 1.0;
    if (r0.x != 0.0 || r0.y != 0.0 || r1.x != 0.0 || r1.y != 0.0) {
        gUv = float2(
            dot(r0.xyz, float3(i.uv, 1.0)),
            dot(r1.xyz, float3(i.uv, 1.0))
        );
        gAlpha = (r0.w > 0.0) ? r0.w : 0.0;
    } else {
        gUv = i.uv;
    }
    float4 tex = gSkinTex[NonUniformResourceIndex(i.skinIndex)].Sample(gWrapSampler, gUv);
    float4 col = tex * i.tint;
    if (col.a < 0.1) {
        discard;
    }
    float fade = (1.0 - i.fogFactor) * gAlpha;
    return float4(col.rgb * fade, col.a);
}
)";

}  // namespace dx12mc::gpu_entities
