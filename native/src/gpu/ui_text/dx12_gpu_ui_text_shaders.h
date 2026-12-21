#pragma once

// Verbatim HLSL shaders for DirectXmod GPU UI & Text (vs_5_1 / ps_5_1 via D3DCompile).

namespace dx12mc::gpu_ui_text {

static const char* kGlyphShaderSrc = R"(
struct GpuGlyphInstance {
    float ox, oy, oz;
    uint light;
    float rx, ry, rz;
    uint flags;
    float ux, uy, uz;
    uint color;
    float u0, v0, u1, v1;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float screenW, screenH, invScreenW, invScreenH;
    uint frameFlags;
    uint3 _pad;
};

StructuredBuffer<GpuGlyphInstance> gGlyphs : register(t0);
Texture2D gFont : register(t1);
Texture2D gLightmap : register(t2);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);

static const uint kFrameFlipY            = 1u;
static const uint kGlyphSeeThrough       = 1u;
static const uint kGlyphSolidBgQuadNoTex = 2u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
    float2 lmUv  : TEXCOORD1;
    float4 color : COLOR0;
    nointerpolation uint flags : TEXCOORD2;
};

float4 unpackArgb8(uint c) {
    return float4(
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    static const float2 kCorners[6] = {
        float2(0.0, 0.0),
        float2(1.0, 0.0),
        float2(1.0, 1.0),
        float2(0.0, 0.0),
        float2(1.0, 1.0),
        float2(0.0, 1.0)
    };

    GpuGlyphInstance g = gGlyphs[iid];
    float2 c = kCorners[vid];
    float3 origin = float3(g.ox, g.oy, g.oz);
    float3 right  = float3(g.rx, g.ry, g.rz);
    float3 up     = float3(g.ux, g.uy, g.uz);
    float3 pos3   = origin + right * c.x + up * c.y;

    float4 clipPos = mul(float4(pos3, 1.0), viewProj);
    if ((frameFlags & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float2 lm = float2((float)(g.light & 0xFFu), (float)((g.light >> 8) & 0xFFu));

    VSOut o;
    o.pos   = clipPos;
    o.uv    = lerp(float2(g.u0, g.v0), float2(g.u1, g.v1), c);
    o.lmUv  = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.color = unpackArgb8(g.color);
    o.flags = g.flags;
    return o;
}

float4 PSMain(VSOut i) : SV_TARGET {
    float4 col = i.color;
    if ((i.flags & kGlyphSolidBgQuadNoTex) == 0u) {
        col *= gFont.Sample(gPointSampler, i.uv);
    }
    if ((i.flags & kGlyphSeeThrough) == 0u) {
        float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
        col.rgb *= lm;
    }
    return col;
}
)";

static const char* kUiQuadShaderSrc = R"(
#ifndef UI_TEX_SLOTS
#define UI_TEX_SLOTS 512
#endif

struct GpuUiQuadInstance {
    float x0, y0, x1, y1;
    float u0, v0, u1, v1;
    int scMinX, scMinY, scMaxX, scMaxY;
    uint color, texSlot, flags, colorBottom;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float screenW, screenH, invScreenW, invScreenH;
    uint frameFlags;
    uint3 _pad;
};

cbuffer UiBatchCB : register(b1) {
    uint gBaseInstance;
};

StructuredBuffer<GpuUiQuadInstance> gQuads : register(t0, space0);
Texture2D gUiTextures[UI_TEX_SLOTS] : register(t0, space1);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);

static const uint kUiSolidNoTex       = 1u;
static const uint kUiAlphaCutout      = 2u;
static const uint kUiVerticalGradient = 4u;
static const uint kUiLinearSample     = 8u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
    float4 color : COLOR0;
    nointerpolation int4 scissor : TEXCOORD1;
    nointerpolation uint texSlot : TEXCOORD2;
    nointerpolation uint flags   : TEXCOORD3;
};

float4 unpackArgb8(uint c) {
    return float4(
        ((c >> 16) & 0xFFu) * (1.0 / 255.0),
        ((c >>  8) & 0xFFu) * (1.0 / 255.0),
        (c & 0xFFu)         * (1.0 / 255.0),
        ((c >> 24) & 0xFFu) * (1.0 / 255.0)
    );
}

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    static const float2 kCorners[6] = {
        float2(0.0, 0.0),
        float2(1.0, 0.0),
        float2(1.0, 1.0),
        float2(0.0, 0.0),
        float2(1.0, 1.0),
        float2(0.0, 1.0)
    };

    GpuUiQuadInstance q = gQuads[gBaseInstance + iid];
    float2 c = kCorners[vid];
    float px = lerp(q.x0, q.x1, c.x);
    float py = lerp(q.y0, q.y1, c.y);

    float ndcX = px * invScreenW * 2.0 - 1.0;
    float ndcY = 1.0 - py * invScreenH * 2.0;

    float4 colTop = unpackArgb8(q.color);

    VSOut o;
    o.pos     = float4(ndcX, ndcY, 0.0, 1.0);
    o.uv      = lerp(float2(q.u0, q.v0), float2(q.u1, q.v1), c);
    o.color   = ((q.flags & kUiVerticalGradient) != 0u)
        ? lerp(colTop, unpackArgb8(q.colorBottom), c.y)
        : colTop;
    o.scissor = int4(q.scMinX, q.scMinY, q.scMaxX, q.scMaxY);
    o.texSlot = q.texSlot;
    o.flags   = q.flags;
    return o;
}

float4 PSMain(VSOut i) : SV_TARGET {
    float2 p = i.pos.xy;
    clip(float4(
        p.x - (float)i.scissor.x,
        (float)i.scissor.z - p.x,
        p.y - (float)i.scissor.y,
        (float)i.scissor.w - p.y
    ));

    float4 col = i.color;
    if ((i.flags & kUiSolidNoTex) == 0u) {
        uint slot = min(i.texSlot, (uint)(UI_TEX_SLOTS - 1));
        col *= gUiTextures[NonUniformResourceIndex(slot)].Sample(gPointSampler, i.uv);
    }
    if ((i.flags & kUiAlphaCutout) != 0u && col.a < 0.5) {
        discard;
    }
    return col;
}
)";

}  // namespace dx12mc::gpu_ui_text
