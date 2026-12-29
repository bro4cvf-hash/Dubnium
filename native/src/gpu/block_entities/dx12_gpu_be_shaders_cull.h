#pragma once

// Embedded cs_5_1 frustum + distance + Hi-Z cull shader for dx12_gpu_block_entities.

namespace dx12mc::gpu_be {

inline const char* kBeCullShaderSrc = R"(
struct GpuBeSectionDesc {
    int ox;
    int oy;
    int oz;
    uint passMode;
    float minX;
    float minY;
    float minZ;
    uint instOffset;
    float maxX;
    float maxY;
    float maxZ;
    uint instCount;
    uint drawVertCount;
    uint uniformSkin;
    uint _pad0;
    uint _pad1;
};

struct GpuBeDrawCmd {
    uint instOffset;
    uint secDxBits;
    uint secDyBits;
    uint secDzBits;
    uint uniformSkin;
    uint vertexCountPerInstance;
    uint instanceCount;
    uint startVertexLocation;
    uint startInstanceLocation;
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

cbuffer CullConst : register(b1) {
    uint maxDrawRanges;
    uint hizMipCount;
    float hizWidth;
    float hizHeight;
    float nearPlane;
    uint hizValid;
};

StructuredBuffer<GpuBeSectionDesc> gSections : register(t0, space0);
Texture2D<float> gHiZ : register(t1, space0);
RWStructuredBuffer<GpuBeDrawCmd> gArgs : register(u0, space0);
RWByteAddressBuffer gCounts : register(u1, space0);

static const uint kFlagFlipY          = 1u;
static const uint kFlagReverseZ       = 2u;
static const uint kFlagEnableHiZ      = 8u;
static const uint kFlagEnableDistCull = 16u;

bool isOccludedHiZ(float3 bMin, float3 bMax) {
    if ((flags & kFlagEnableHiZ) == 0u || hizValid == 0u || hizMipCount == 0u
        || hizWidth <= 1.0 || hizHeight <= 1.0) {
        return false;
    }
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
    float minZ = 1.0, maxZ = 0.0;
    float nearGuard = max(nearPlane, 0.05);

    [unroll]
    for (uint i = 0; i < 8; ++i) {
        float4 clip = mul(float4(corners[i], 1.0), viewProj);
        if (clip.w <= nearGuard) return false;
        float invW = 1.0 / clip.w;
        float nx = clip.x * invW;
        float ny = clip.y * invW;
        float nz = clip.z * invW;
        minX = min(minX, nx); maxX = max(maxX, nx);
        minY = min(minY, ny); maxY = max(maxY, ny);
        minZ = min(minZ, nz); maxZ = max(maxZ, nz);
    }

    minX = clamp(minX, -1.0, 1.0); maxX = clamp(maxX, -1.0, 1.0);
    minY = clamp(minY, -1.0, 1.0); maxY = clamp(maxY, -1.0, 1.0);
    minZ = clamp(minZ, 0.0, 1.0);  maxZ = clamp(maxZ, 0.0, 1.0);

    float u0 = minX * 0.5 + 0.5;
    float u1 = maxX * 0.5 + 0.5;
    float v0, v1;
    if ((flags & kFlagFlipY) != 0u) {
        v0 = minY * 0.5 + 0.5;
        v1 = maxY * 0.5 + 0.5;
    } else {
        v0 = 0.5 - maxY * 0.5;
        v1 = 0.5 - minY * 0.5;
    }

    float pxW = max((u1 - u0) * hizWidth, 1.0);
    float pxH = max((v1 - v0) * hizHeight, 1.0);
    int mip = clamp((int)ceil(log2(max(pxW, pxH))), 0, (int)hizMipCount - 1);
    int pw = max(1, (int)hizWidth);
    int ph = max(1, (int)hizHeight);
    int mw = max(1, pw >> mip);
    int mh = max(1, ph >> mip);
    int x0 = min((int)((uint)clamp((int)floor(u0 * hizWidth),  0, pw - 1) >> (uint)mip), mw - 1);
    int x1 = min((int)((uint)clamp((int)floor(u1 * hizWidth),  0, pw - 1) >> (uint)mip), mw - 1);
    int y0 = min((int)((uint)clamp((int)floor(v0 * hizHeight), 0, ph - 1) >> (uint)mip), mh - 1);
    int y1 = min((int)((uint)clamp((int)floor(v1 * hizHeight), 0, ph - 1) >> (uint)mip), mh - 1);

    float d00 = gHiZ.Load(int3(x0, y0, mip));
    float d10 = gHiZ.Load(int3(x1, y0, mip));
    float d01 = gHiZ.Load(int3(x0, y1, mip));
    float d11 = gHiZ.Load(int3(x1, y1, mip));
    if ((flags & kFlagReverseZ) != 0u) {
        float hizMin = min(min(d00, d10), min(d01, d11));
        return maxZ < (hizMin - 1e-5);
    }
    float hizMax = max(max(d00, d10), max(d01, d11));
    return minZ > (hizMax + 1e-5);
}

[numthreads(64, 1, 1)]
void CSMain(uint3 dtid : SV_DispatchThreadID) {
    uint idx = dtid.x;
    if (idx >= sectionCount) return;

    GpuBeSectionDesc sec = gSections[idx];
    if (sec.instCount == 0u || sec.drawVertCount == 0u || sec.passMode >= 6u) return;

    float3 secRel = float3(
        (float)(sec.ox - camBlockX) - camFracX,
        (float)(sec.oy - camBlockY) - camFracY,
        (float)(sec.oz - camBlockZ) - camFracZ
    );
    float3 bMin = secRel + float3(sec.minX, sec.minY, sec.minZ);
    float3 bMax = secRel + float3(sec.maxX, sec.maxY, sec.maxZ);

    if ((flags & kFlagEnableDistCull) != 0u && maxDistSq > 0.0) {
        float3 closest = clamp(float3(0.0, 0.0, 0.0), bMin, bMax);
        if (dot(closest, closest) > maxDistSq) return;
    }

    [unroll]
    for (uint p = 0; p < 6; ++p) {
        float4 pl = frustumPlanes[p];
        float3 pv = float3(
            pl.x >= 0.0 ? bMax.x : bMin.x,
            pl.y >= 0.0 ? bMax.y : bMin.y,
            pl.z >= 0.0 ? bMax.z : bMin.z
        );
        if (dot(pl.xyz, pv) + pl.w < 0.0) return;
    }

    if (isOccludedHiZ(bMin, bMax)) return;

    uint dstIdx;
    gCounts.InterlockedAdd(sec.passMode * 4u, 1u, dstIdx);
    if (dstIdx >= maxDrawRanges) return;

    GpuBeDrawCmd cmd;
    cmd.instOffset = sec.instOffset;
    cmd.secDxBits = asuint(secRel.x);
    cmd.secDyBits = asuint(secRel.y);
    cmd.secDzBits = asuint(secRel.z);
    cmd.uniformSkin = sec.uniformSkin;
    cmd.vertexCountPerInstance = sec.drawVertCount;
    cmd.instanceCount = sec.instCount;
    cmd.startVertexLocation = 0u;
    cmd.startInstanceLocation = 0u;
    gArgs[sec.passMode * maxDrawRanges + dstIdx] = cmd;
}
)";

}  // namespace dx12mc::gpu_be
