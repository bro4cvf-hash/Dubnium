#pragma once

// Shared HLSL snippets concatenated into both Tier B (gpu_entities) and Tier A (gpu_be) shaders.
// compileShaderCached() passes pInclude = nullptr, so C++ string concatenation replaces #include.

namespace dx12mc::gpu_entities {

inline const char* kEntityHlslCommon = R"(
struct GpuEntityMeshDesc {
    uint baseIndex;
    uint indexCount;
    int baseVertex;
    uint flags;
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

// MC 26.x submit.tintedColor() is ARGB8 (0xAARRGGBB).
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

float4 applyBiasAndFlip(float4 clipPos, uint biasBucket, uint frameFlags, uint reverseZBit, uint flipYBit) {
    if (biasBucket != 0u) {
        // Deterministic per-entity clip-Z tie-breaker (1..127 * 2e-6, max 0.0254%).
        float bias = (float)biasBucket * 2.0e-6;
        if ((frameFlags & reverseZBit) != 0u) {
            clipPos.z *= (1.0 - bias);
        } else {
            clipPos.z = min(clipPos.z * (1.0 + bias), clipPos.w);
        }
    }
    if ((frameFlags & flipYBit) != 0u) {
        clipPos.y = -clipPos.y;
    }
    return clipPos;
}

float evalEntityLight(float3 wn, float3 lightDir0, float3 lightDir1, bool isEmissive) {
    if (isEmissive) return 1.0;
    float l0 = max(0.0, dot(wn, lightDir0));
    float l1 = max(0.0, dot(wn, lightDir1));
    return min(1.0, (l0 + l1) * 0.6 + 0.4);
}

float evalFog(float viewDist, uint frameFlags, uint enableFogBit, float fogStart, float fogEnd, float fogAlpha) {
    if ((frameFlags & enableFogBit) != 0u && fogEnd > fogStart && fogAlpha > 0.0) {
        return saturate((viewDist - fogStart) / (fogEnd - fogStart)) * fogAlpha;
    }
    return 0.0;
}

float4 evalOverlay(uint ovPack) {
    uint ovU = ovPack & 0xFFu;
    uint ovV = (ovPack >> 8) & 0xFFu;
    if (ovV < 8u && ovV > 0u) {
        return float4(1.0, 0.0, 0.0, 0.5);
    } else if (ovU > 0u) {
        return float4(1.0, 1.0, 1.0, saturate((float)ovU / 15.0));
    }
    return float4(0.0, 0.0, 0.0, 0.0);
}

float4 sampleSkinPoint(Texture2D tex, SamplerState ptSampler, float2 uv) {
    return tex.SampleLevel(ptSampler, uv, 0.0);
}
)";

}  // namespace dx12mc::gpu_entities
