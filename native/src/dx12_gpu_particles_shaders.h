#pragma once

// Embedded HLSL shaders (vs_5_1 / ps_5_1 / cs_5_1) for dx12_gpu_particles.

namespace dx12mc::gpu_particles {

// ---------------------------------------------------------------------------
// HLSL Shaders (vs_5_1 / ps_5_1 via D3DCompile)
// ---------------------------------------------------------------------------

inline const char* kParticleShaderSrc = R"(
struct GpuParticleInstance {
    float x, y, z, size;
    float u0, v0, u1, v1;
    uint qxy;
    uint qzw;
    uint color;
    uint light;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float alphaCutoff;
    uint flags;
    uint2 _pad;
};

StructuredBuffer<GpuParticleInstance> gParticles : register(t0);
Texture2D gAtlas : register(t1);
Texture2D gLightmap : register(t2);

SamplerState gPointSampler  : register(s0);
SamplerState gLinearSampler : register(s1);

static const uint kFrameFlipY  = 1u;
static const uint kFrameCutout = 4u;

struct VSOut {
    float4 pos   : SV_POSITION;
    float2 uv    : TEXCOORD0;
    float2 lmUv  : TEXCOORD1;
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

float4 unpackSnorm16Quat(uint qxy, uint qzw) {
    int qx = (int)(qxy << 16) >> 16;
    int qy = (int)qxy >> 16;
    int qz = (int)(qzw << 16) >> 16;
    int qw = (int)qzw >> 16;
    float4 q = float4(
        max(-1.0, (float)qx * (1.0 / 32767.0)),
        max(-1.0, (float)qy * (1.0 / 32767.0)),
        max(-1.0, (float)qz * (1.0 / 32767.0)),
        max(-1.0, (float)qw * (1.0 / 32767.0))
    );
    float lenSq = dot(q, q);
    if (lenSq < 1e-6) {
        return float4(0.0, 0.0, 0.0, 1.0);
    }
    return q * rsqrt(lenSq);
}

float3 rotateByQuat(float3 v, float4 q) {
    float3 t = 2.0 * cross(q.xyz, v);
    return v + q.w * t + cross(q.xyz, t);
}

VSOut VSMain(uint vid : SV_VertexID, uint iid : SV_InstanceID) {
    static const float2 kCorners[6] = {
        float2(-1.0, -1.0),
        float2( 1.0, -1.0),
        float2( 1.0,  1.0),
        float2(-1.0, -1.0),
        float2( 1.0,  1.0),
        float2(-1.0,  1.0)
    };
    static const float2 kUvLerp[6] = {
        float2(0.0, 1.0),
        float2(1.0, 1.0),
        float2(1.0, 0.0),
        float2(0.0, 1.0),
        float2(1.0, 0.0),
        float2(0.0, 0.0)
    };

    GpuParticleInstance p = gParticles[iid];
    float2 corner = kCorners[vid] * p.size;
    float4 q = unpackSnorm16Quat(p.qxy, p.qzw);
    float3 localPos = rotateByQuat(float3(corner, 0.0), q);
    float3 relPos = localPos + float3(p.x, p.y, p.z);

    float4 clipPos = mul(float4(relPos, 1.0), viewProj);
    if ((flags & kFrameFlipY) != 0u) {
        clipPos.y = -clipPos.y;
    }

    float2 lm = float2((float)(p.light & 0xFFu), (float)((p.light >> 8) & 0xFFu));

    VSOut o;
    o.pos = clipPos;
    o.uv = lerp(float2(p.u0, p.v0), float2(p.u1, p.v1), kUvLerp[vid]);
    o.lmUv = clamp(lm * (1.0 / 256.0) + (0.5 / 16.0), 0.5 / 16.0, 15.5 / 16.0);
    o.color = unpackArgb8(p.color);
    return o;
}

float4 PSMainOpaque(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    if (col.a < alphaCutoff) {
        discard;
    }
    float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
    col.rgb *= lm;
    return col;
}

float4 PSMainTranslucent(VSOut i) : SV_TARGET {
    float4 col = gAtlas.Sample(gPointSampler, i.uv) * i.color;
    float3 lm = gLightmap.Sample(gLinearSampler, i.lmUv).rgb;
    col.rgb *= lm;
    return col;
}
)";

// ---------------------------------------------------------------------------
// HLSL Compute Shader: Conservative Hi-Z Occlusion Cull (cs_5_1)
// ---------------------------------------------------------------------------

inline const char* kParticleCullCsSrc = R"(
struct GpuParticleInstance {
    float x, y, z, size;
    float u0, v0, u1, v1;
    uint qxy;
    uint qzw;
    uint color;
    uint light;
};

cbuffer FrameCB : register(b0) {
    row_major float4x4 viewProj;
    float alphaCutoff;
    uint flags;
    uint2 _pad;
};

cbuffer CullParams : register(b1) {
    uint particleCount;
    uint hizWidth;
    uint hizHeight;
    uint hizMipCount;
    uint hizReverseZ;
    uint3 _cullPad;
};

StructuredBuffer<GpuParticleInstance> gInParticles : register(t0);
Texture2D<float> gHiZ : register(t1);
RWStructuredBuffer<GpuParticleInstance> gOutParticles : register(u0);
RWByteAddressBuffer gDrawArgs : register(u1);  // D3D12_DRAW_ARGUMENTS: {6, aliveCount, 0, 0}

static const uint kFrameFlipY = 1u;

bool isParticleOccludedHiZ(float3 center, float size) {
    if (hizMipCount == 0u || hizWidth <= 1u || hizHeight <= 1u) {
        return false;
    }

    // Conservative bounding cube radius around camera-relative center to cover rotated quads.
    float radius = max(abs(size), 0.25) * 1.5;
    float3 bMin = center - radius;
    float3 bMax = center + radius;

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
    float minZ = 1.0;  // forward-Z: nearest corner has smallest Z
    float maxZ = 0.0;  // reverse-Z: nearest corner has largest Z

    [unroll]
    for (uint i = 0; i < 8; ++i) {
        float4 clip = mul(float4(corners[i], 1.0), viewProj);
        if (clip.w <= 0.01) {
            return false;  // crosses near plane -> conservatively visible
        }
        float invW = 1.0 / clip.w;
        float ndcX = clip.x * invW;
        float ndcY = clip.y * invW;
        float ndcZ = clip.z * invW;
        if (ndcZ < 0.0 || ndcZ > 1.0) {
            return false;  // outside depth range -> stay conservative
        }
        minX = min(minX, ndcX);
        maxX = max(maxX, ndcX);
        minY = min(minY, ndcY);
        maxY = max(maxY, ndcY);
        minZ = min(minZ, ndcZ);
        maxZ = max(maxZ, ndcZ);
    }

    // Keep particles crossing the screen edge conservatively visible.
    if (minX < -1.0 || maxX > 1.0 || minY < -1.0 || maxY > 1.0) {
        return false;
    }

    float u0 = minX * 0.5 + 0.5;
    float u1 = maxX * 0.5 + 0.5;
    float v0, v1;
    if ((flags & kFrameFlipY) != 0u) {
        v0 = minY * 0.5 + 0.5;
        v1 = maxY * 0.5 + 0.5;
    } else {
        v0 = 0.5 - maxY * 0.5;
        v1 = 0.5 - minY * 0.5;
    }

    float fW = (float)hizWidth;
    float fH = (float)hizHeight;
    float pxW = max((u1 - u0) * fW, 1.0);
    float pxH = max((v1 - v0) * fH, 1.0);
    int mip = clamp((int)ceil(log2(max(pxW, pxH))), 0, (int)hizMipCount - 1);

    int mw = max(1, (int)hizWidth >> mip);
    int mh = max(1, (int)hizHeight >> mip);
    int x0 = clamp((int)floor(u0 * (float)mw), 0, mw - 1);
    int x1 = clamp((int)floor(u1 * (float)mw), 0, mw - 1);
    int y0 = clamp((int)floor(v0 * (float)mh), 0, mh - 1);
    int y1 = clamp((int)floor(v1 * (float)mh), 0, mh - 1);

    float d00 = gHiZ.Load(int3(x0, y0, mip));
    float d10 = gHiZ.Load(int3(x1, y0, mip));
    float d01 = gHiZ.Load(int3(x0, y1, mip));
    float d11 = gHiZ.Load(int3(x1, y1, mip));

    if (hizReverseZ != 0u) {
        float hizMin = min(min(d00, d10), min(d01, d11));
        return maxZ < (hizMin - 1e-4);
    }
    float hizMax = max(max(d00, d10), max(d01, d11));
    return minZ > (hizMax + 1e-4);
}

[numthreads(64, 1, 1)]
void CSMain(uint3 dtid : SV_DispatchThreadID) {
    uint idx = dtid.x;
    if (idx >= particleCount) {
        return;
    }

    GpuParticleInstance p = gInParticles[idx];
    if (isParticleOccludedHiZ(float3(p.x, p.y, p.z), p.size)) {
        return;
    }

    uint dstIdx = 0;
    gDrawArgs.InterlockedAdd(4, 1, dstIdx);  // offset 4 = D3D12_DRAW_ARGUMENTS::InstanceCount
    gOutParticles[dstIdx] = p;
}
)";

}  // namespace dx12mc::gpu_particles
