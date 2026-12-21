#pragma once

// Embedded HLSL shaders (vs_5_1 / ps_5_1) for dx12_gpu_items.

namespace dx12mc::gpu_items {

// ---------------------------------------------------------------------------
// HLSL Shaders (vs_5_1 / ps_5_1 via D3DCompile)
// ---------------------------------------------------------------------------

inline const char* kItemShaderSrc = R"(
struct GpuItemVertex {
    float px;
    float py;
    float pz;
    float u;
    float v;
    uint packedNormal;
    uint color;
    uint _reserved;
};

struct GpuItemInstance {
    float4 m0;
    float4 m1;
    float4 m2;
    uint tintColor;
    uint lightOverlay;
    uint flags;
    uint baseIndex;
    uint indexCount;
    int baseVertex;
    uint _pad0;
    uint _pad1;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float4 lightDir0;
    float4 lightDir1;
    float4 glintTransform;  // xy = offset, zw = scale
    float alphaCutoff;
    uint frameFlags;
    uint2 _padFrame;
    float4 glintRow0;       // (m00, m01, tx, glintStrength); all-0 -> fallback to glintTransform
    float4 glintRow1;       // (m10, m11, ty, 0)
};

cbuffer DrawConst : register(b1) {
    uint baseInstance;
};

StructuredBuffer<GpuItemInstance> gInstances : register(t0, space0);
StructuredBuffer<GpuItemVertex> gVertices    : register(t1, space0);
StructuredBuffer<uint> gIndices              : register(t2, space0);
Texture2D gAtlas                             : register(t3, space0);
Texture2D gLightmap                          : register(t4, space0);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);
SamplerState gWrapSampler   : register(s2);

static const uint kFrameFlipY = 1u;

struct VSIn {
    float3 pos    : POSITION;
    float2 uv     : TEXCOORD0;
    float4 normal : NORMAL;
    float4 color  : COLOR0;
};

struct VSOut {
    float4 pos     : SV_POSITION;
    float2 uv      : TEXCOORD0;
    float2 lmUv    : TEXCOORD1;
    float4 color   : COLOR0;
    float  itemLit : TEXCOORD2;
    nointerpolation float4 ovOverlay : TEXCOORD3;
};

// ARGB8 (0xAARRGGBB)
float4 unpackArgb8(uint c) {
    return float4(
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

// RGBA8 (R | G<<8 | B<<16 | A<<24)
float4 unpackRgba8(uint c) {
    return float4(
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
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

VSOut evalItemVertex(GpuItemInstance inst, float3 lp, float2 uv, float3 ln, float4 vtxColor) {
    VSOut o;
    float3 relPos = float3(
        dot(inst.m0.xyz, lp) + inst.m0.w,
        dot(inst.m1.xyz, lp) + inst.m1.w,
        dot(inst.m2.xyz, lp) + inst.m2.w
    );

    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    if ((frameFlags & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float3 wn = float3(
        dot(inst.m0.xyz, ln),
        dot(inst.m1.xyz, ln),
        dot(inst.m2.xyz, ln)
    );
    float wnLenSq = dot(wn, wn);
    wn = (wnLenSq > 1e-8) ? (wn * rsqrt(wnLenSq)) : float3(0.0, 1.0, 0.0);

    float l0 = max(0.0, dot(wn, lightDir0.xyz));
    float l1 = max(0.0, dot(wn, lightDir1.xyz));
    float itemLit = min(1.0, (l0 + l1) * 0.6 + 0.4);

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

    o.pos = clipPos;
    o.uv = uv;
    o.lmUv = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.color = vtxColor * unpackArgb8(inst.tintColor);
    o.itemLit = itemLit;
    o.ovOverlay = ovOverlay;
    return o;
}

VSOut VSMainPull(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    GpuItemInstance inst = gInstances[baseInstance + iid];
    if (vid >= inst.indexCount) {
        // Quiet NaN discards padded bucket vertices without clip artifacts.
        float nanVal = asfloat(0x7fc00000u);
        VSOut o;
        o.pos = float4(nanVal, nanVal, nanVal, 1.0);
        o.uv = float2(0.0, 0.0);
        o.lmUv = float2(0.0, 0.0);
        o.color = float4(0.0, 0.0, 0.0, 0.0);
        o.itemLit = 0.0;
        o.ovOverlay = float4(0.0, 0.0, 0.0, 0.0);
        return o;
    }

    uint localIdx = gIndices[inst.baseIndex + vid];
    uint vIdx = (uint)(inst.baseVertex + (int)localIdx);
    GpuItemVertex v = gVertices[vIdx];
    return evalItemVertex(
        inst,
        float3(v.px, v.py, v.pz),
        float2(v.u, v.v),
        unpackSnorm8Normal(v.packedNormal),
        unpackRgba8(v.color)
    );
}

VSOut VSMainMega(VSIn input) {
    GpuItemInstance inst = gInstances[baseInstance];
    return evalItemVertex(inst, input.pos, input.uv, input.normal.xyz, input.color);
}

float4 applyOverlayAndLight(float4 col, VSOut i) {
    col.rgb = lerp(col.rgb, i.ovOverlay.rgb, i.ovOverlay.a);
    float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
    col.rgb *= lm * i.itemLit;
    return col;
}

float4 PSMainOpaque(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    return applyOverlayAndLight(col, i);
}

float4 PSMainCutout(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    if (col.a < alphaCutoff) {
        discard;
    }
    return applyOverlayAndLight(col, i);
}

float4 PSMainTranslucent(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    return applyOverlayAndLight(col, i);
}

float4 PSMainGlint(VSOut i) : SV_TARGET {
    float2 gUv;
    float gStrength = 1.0;
    if (glintRow0.x != 0.0 || glintRow0.y != 0.0 || glintRow1.x != 0.0 || glintRow1.y != 0.0) {
        gUv = float2(
            dot(glintRow0.xyz, float3(i.uv, 1.0)),
            dot(glintRow1.xyz, float3(i.uv, 1.0))
        );
        gStrength = (glintRow0.w > 0.0) ? glintRow0.w : 0.0;
    } else {
        float2 gScale = (glintTransform.z != 0.0 || glintTransform.w != 0.0)
            ? glintTransform.zw
            : float2(1.0, 1.0);
        gUv = i.uv * gScale + glintTransform.xy;
    }
    float4 tex = gAtlas.Sample(gWrapSampler, gUv);
    if (tex.a < 0.1) {
        discard;
    }
    return float4(tex.rgb * gStrength, tex.a);
}
)";

}  // namespace dx12mc::gpu_items
