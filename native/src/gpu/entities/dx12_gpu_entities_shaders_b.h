#pragma once

// Embedded HLSL shadow shader (vs_5_1 / ps_5_1) for dx12_gpu_entities.

namespace dx12mc::gpu_entities {

inline const char* kShadowShaderSrc = R"(
struct GpuShadowInstance {
    float4 m0;
    float4 m1;
    float4 m2;
    float minX;
    float maxX;
    float y;
    float minZ;
    float maxZ;
    float radius;
    float alpha;
    float _pad;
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
    float4 entityGlintRow0;
    float4 entityGlintRow1;
    float4 armorGlintRow0;
    float4 armorGlintRow1;
    uint4  _reserved[4];
};

cbuffer DrawConst : register(b1) {
    uint instanceIdx;
};

StructuredBuffer<GpuShadowInstance> gShadows : register(t2, space0);
Texture2D gShadowTex : register(t3, space0);
SamplerState gLinearSampler : register(s1);

static const uint kFrameFlipY = 1u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
    float  alpha : TEXCOORD1;
};

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    VSOut o;
    GpuShadowInstance s = gShadows[instanceIdx + iid];

    float px = ((vid == 2u) || (vid == 3u)) ? s.maxX : s.minX;
    float pz = ((vid == 1u) || (vid == 2u)) ? s.maxZ : s.minZ;
    float3 lp = float3(px, s.y, pz);

    float3 relPos = float3(
        dot(s.m0.xyz, lp) + s.m0.w,
        dot(s.m1.xyz, lp) + s.m1.w,
        dot(s.m2.xyz, lp) + s.m2.w
    );

    // Match vanilla RenderTypes.ENTITY_SHADOW LayeringTransform.VIEW_OFFSET_Z_LAYERING:
    // ProjectionType.PERSPECTIVE scales camera-relative positions by (1 - 1/4096) so
    // coplanar shadow quads sit cleanly in front of terrain without screen-space shift.
    static const float kViewOffsetZScale = 4095.0 / 4096.0;
    float4 clipPos = mul(float4(relPos * kViewOffsetZScale, 1.0), viewProj);
    if ((asuint(flagsRaw) & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float invDiam = (s.radius > 1e-5) ? (0.5 / s.radius) : 0.0;
    o.pos = clipPos;
    o.uv = float2(-lp.x * invDiam + 0.5, -lp.z * invDiam + 0.5);
    o.alpha = s.alpha;
    return o;
}

float4 PSMain(VSOut i) : SV_TARGET {
    float4 tex = gShadowTex.Sample(gLinearSampler, i.uv);
    float a = tex.a * i.alpha;
    if (a <= 0.001) discard;
    return float4(tex.rgb, a);
}
)";

}  // namespace dx12mc::gpu_entities
