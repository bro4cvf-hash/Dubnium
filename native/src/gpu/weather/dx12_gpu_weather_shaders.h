#pragma once

// Verbatim HLSL shaders for DirectXmod GPU weather (vs_5_1 / ps_5_1 via D3DCompile).

namespace dx12mc::gpu_weather {

static const char* kWeatherShaderSrc = R"(
struct GpuWeatherColumn {
    float x, z;
    float yMin, yMax;
    float uOffset, vOffset;
    uint color;
    uint flags;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float time;
    float rainLevel;
    float alphaScale;
    uint flags;
    float camPosX;
    float camPosY;
    float camPosZ;
    float _pad;
};

StructuredBuffer<GpuWeatherColumn> gColumns : register(t0);
Texture2D gWeatherTex : register(t1);
Texture2D gLightmap : register(t2);

SamplerState gWeatherSampler  : register(s2);  // linear + wrap (universal RS s2)
SamplerState gLightmapSampler : register(s1);  // linear + clamp (universal RS s1)

static const uint kFrameFlipY = 1u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
    float4 color : COLOR0;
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
    // 2 triangles forming a vertical quad ribbon:
    //   x in [-0.5, +0.5] across column width, y in [0, 1] bottom->top
    static const float2 kCorners[6] = {
        float2(-0.5, 0.0),
        float2( 0.5, 0.0),
        float2( 0.5, 1.0),
        float2(-0.5, 0.0),
        float2( 0.5, 1.0),
        float2(-0.5, 1.0)
    };

    GpuWeatherColumn col = gColumns[iid];
    float2 corner = kCorners[vid];

    // Camera-facing horizontal billboard axis perpendicular to (col.x, col.z)
    float2 toCol = float2(col.x, col.z);
    float distSq = dot(toCol, toCol);
    float2 rightXZ = (distSq > 1e-6)
        ? (float2(-toCol.y, toCol.x) * rsqrt(distSq))
        : float2(1.0, 0.0);

    float relX = col.x + rightXZ.x * corner.x;
    float relZ = col.z + rightXZ.y * corner.x;
    float relY = lerp(col.yMin, col.yMax, corner.y);

    float4 clipPos = mul(float4(relX, relY, relZ, 1.0), viewProj);
    if ((flags & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float u = (corner.x + 0.5) + col.uOffset;
    float v = (col.yMax - relY) * 0.25 + col.vOffset;

    VSOut o;
    o.pos = clipPos;
    o.uv = float2(u, v);
    o.color = unpackArgb8(col.color);
    return o;
}

float4 PSMain(VSOut i) : SV_TARGET {
    float4 col = gWeatherTex.Sample(gWeatherSampler, i.uv) * i.color;
    col.a *= alphaScale;
    // Skip ROP read-modify-write blending AND lightmap fetch on empty ribbon texels.
    if (col.a <= (1.0 / 255.0)) {
        discard;
    }
    // Sample sky light column (block=0, sky=15) so rain/snow tracks day/night cycle.
    // Falls back to 1x1 white texture (1,1,1) when lightmap is unbound.
    float3 lm = gLightmap.Sample(gLightmapSampler, float2(0.5 / 16.0, 15.5 / 16.0)).rgb;
    col.rgb *= lm;
    return col;
}
)";

}  // namespace dx12mc::gpu_weather
