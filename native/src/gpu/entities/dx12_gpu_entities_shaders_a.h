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
struct GpuDynamicPartInstance {
    float4 m0;
    float4 m1;
    float4 m2;
    uint tintColor;
    uint lightOverlay;
    uint skinFlagsBias; // skinIndex[0..11] | flags[12..23] | biasBucket[24..30] | 0[31]
    uint meshAndSprite; // meshId[0..15] | spriteId[16..31]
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
    float secDx;
    float secDy;
    float secDz;
};

StructuredBuffer<GpuDynamicPartInstance> gPartInstances : register(t0, space0);
Texture2D gLightmap : register(t1, space0);
StructuredBuffer<GpuEntityVertexPull> gVertexArena : register(t4, space0);
StructuredBuffer<uint> gIndexArena : register(t5, space0);
StructuredBuffer<GpuEntityMeshDesc> gMeshes : register(t6, space0);
StructuredBuffer<float4> gSprites : register(t7, space0);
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

VSOut evalEntityVertex(GpuDynamicPartInstance inst, float3 lp, float2 uv, float3 ln) {
    VSOut o;
    uint skinIndex  = inst.skinFlagsBias & 0xFFFu;
    uint instFlags  = (inst.skinFlagsBias >> 12) & 0xFFFu;
    uint biasBucket = (inst.skinFlagsBias >> 24) & 0x7Fu;
    uint spriteId   = (inst.meshAndSprite >> 16) & 0xFFFFu;

    float3 relPos = float3(
        dot(inst.m0.xyz, lp) + inst.m0.w,
        dot(inst.m1.xyz, lp) + inst.m1.w,
        dot(inst.m2.xyz, lp) + inst.m2.w
    );

    uint fFlags = asuint(flagsRaw);
    float4 clipPos = applyBiasAndFlip(mul(float4(relPos, 1.0), viewProj),
        biasBucket, fFlags, kFrameReverseZ, kFrameFlipY);

    float3 wn = float3(
        dot(inst.m0.xyz, ln),
        dot(inst.m1.xyz, ln),
        dot(inst.m2.xyz, ln)
    );
    float wnLenSq = dot(wn, wn);
    wn = (wnLenSq > 1e-8) ? (wn * rsqrt(wnLenSq)) : float3(0.0, 1.0, 0.0);

    float entityLight = evalEntityLight(wn, lightDir0.xyz, lightDir1.xyz, (instFlags & kInstEmissive) != 0u);
    float2 lm = float2(inst.lightOverlay & 0xFFu, (inst.lightOverlay >> 8) & 0xFFu);
    float4 ovOverlay = evalOverlay((inst.lightOverlay >> 16) & 0xFFFFu);
    float fogFactor = evalFog(length(relPos), fFlags, kFrameEnableFog, fogStart, fogEnd, fogColor.a);

    if ((instFlags & kInstSpriteUv) != 0u) {
        float4 sp = gSprites[spriteId];
        uv = lerp(sp.xy, sp.zw, uv);
    }

    o.pos = clipPos;
    o.tint = unpackTintArgb8(inst.tintColor);
    o.uv = uv;
    o.lmUv = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.fogFactor = fogFactor;
    o.entityLit = entityLight;
    o.skinIndex = min(skinIndex, (uint)(ENTITY_SKIN_TEX_SLOTS - 1));
    o.flags = instFlags;
    o.ovOverlay = ovOverlay;
    return o;
}

VSOut VSMain(VSIn input) {
    GpuDynamicPartInstance inst = gPartInstances[instanceIdx];
    return evalEntityVertex(inst, input.pos, input.uv, input.normal.xyz);
}

VSOut VSMainPull(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    GpuDynamicPartInstance inst = gPartInstances[instanceIdx + iid];
    inst.m0.w += secDx;
    inst.m1.w += secDy;
    inst.m2.w += secDz;
    uint meshId = inst.meshAndSprite & 0xFFFFu;
    GpuEntityMeshDesc mesh = gMeshes[meshId];
    if (vid >= mesh.indexCount) {
        // Degenerate zero-area w=0 clip discard (replaces quiet NaN).
        VSOut o;
        o.pos = float4(0.0, 0.0, 0.0, 0.0);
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

    uint localIdx = gIndexArena[mesh.baseIndex + vid];
    uint vIdx = (uint)(mesh.baseVertex + (int)localIdx);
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
    return sampleSkinPoint(gSkinTex[NonUniformResourceIndex(skinIdx)], gPointSampler, uv);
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

float4 PSOutlineMain(VSOut i) : SV_TARGET {
    float a = sampleEntityPoint(i.skinIndex, i.uv).a;
    if (a < (1.0 / 255.0)) {
        discard;
    }
    return i.tint;
}
)";

}  // namespace dx12mc::gpu_entities
