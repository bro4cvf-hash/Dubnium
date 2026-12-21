#pragma once

// Verbatim HLSL compute shaders for DirectXmod GPU animated textures (cs_5_1 via D3DCompile).

namespace dx12mc::gpu_anim_tex {

static const char* kAnimTexShaderSrc = R"(
#ifndef ANIM_TEX_FRAME_SLOTS
#define ANIM_TEX_FRAME_SLOTS 1024
#endif

struct AnimSpriteUpdate {
    uint srcASlot;
    uint srcBSlot;
    uint dstX;
    uint dstY;
    uint width;
    uint height;
    uint mipLevel;
    uint flags;
    float blendFactor;
    uint padding;
    uint pad1;
    uint pad2;
};

cbuffer AnimParams : register(b1) {
    uint updateCount;
    uint baseOffset;
    uint maxTileDim;
    uint pad0;
};

StructuredBuffer<AnimSpriteUpdate> gUpdates : register(t0, space0);
Texture2D<float4> gFrames[ANIM_TEX_FRAME_SLOTS] : register(t0, space1);
RWTexture2D<float4> gAtlasMip : register(u0, space0);

[numthreads(8, 8, 1)]
void CSMain(uint3 dtid : SV_DispatchThreadID) {
    if (dtid.z >= updateCount) {
        return;
    }

    AnimSpriteUpdate u = gUpdates[baseOffset + dtid.z];
    uint paddedW = u.width + 2u * u.padding;
    uint paddedH = u.height + 2u * u.padding;
    if (dtid.x >= paddedW || dtid.y >= paddedH) {
        return;
    }
    if (u.srcASlot >= ANIM_TEX_FRAME_SLOTS) {
        return;
    }

    int2 srcXY = clamp(
        int2(dtid.xy) - int(u.padding),
        int2(0, 0),
        int2(int(max(1u, u.width) - 1u), int(max(1u, u.height) - 1u)));

    float4 colA = gFrames[NonUniformResourceIndex(u.srcASlot)].Load(int3(srcXY, int(u.mipLevel)));
    float4 outCol = colA;

    if ((u.flags & 1u) != 0u && u.srcBSlot < ANIM_TEX_FRAME_SLOTS) {
        float4 colB = gFrames[NonUniformResourceIndex(u.srcBSlot)].Load(int3(srcXY, int(u.mipLevel)));
        outCol = lerp(colA, colB, u.blendFactor);
    }

    gAtlasMip[uint2(u.dstX + dtid.x, u.dstY + dtid.y)] = outCol;
}

[numthreads(8, 8, 1)]
void CSMainStep(uint3 dtid : SV_DispatchThreadID) {
    if (dtid.z >= updateCount) {
        return;
    }

    AnimSpriteUpdate u = gUpdates[baseOffset + dtid.z];
    uint paddedW = u.width + 2u * u.padding;
    uint paddedH = u.height + 2u * u.padding;
    if (dtid.x >= paddedW || dtid.y >= paddedH) {
        return;
    }
    if (u.srcASlot >= ANIM_TEX_FRAME_SLOTS) {
        return;
    }

    int2 srcXY = clamp(
        int2(dtid.xy) - int(u.padding),
        int2(0, 0),
        int2(int(max(1u, u.width) - 1u), int(max(1u, u.height) - 1u)));

    gAtlasMip[uint2(u.dstX + dtid.x, u.dstY + dtid.y)] =
        gFrames[NonUniformResourceIndex(u.srcASlot)].Load(int3(srcXY, int(u.mipLevel)));
}
)";

}  // namespace dx12mc::gpu_anim_tex
