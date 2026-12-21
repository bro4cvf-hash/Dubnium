// Embedded HLSL compute shader for DLSS / XeSS depth copy and camera motion vectors.
#pragma once

namespace dx12mc {

inline const char* kDlssMvShader = R"(
cbuffer Params : register(b0, space0)
{
    row_major float4x4 curVP;
    row_major float4x4 invVPJittered;
    row_major float4x4 prevVP;
    float2 renderSize;
    float2 pad;
};

Texture2D<float> inDepth : register(t0, space0);
RWTexture2D<float> outDepth : register(u0, space0);
RWTexture2D<float2> outMv : register(u1, space0);

[numthreads(8, 8, 1)]
void main(uint3 tid : SV_DispatchThreadID)
{
    uint w = (uint)renderSize.x;
    uint h = (uint)renderSize.y;
    if (tid.x >= w || tid.y >= h) return;

    float d = inDepth.Load(int3(tid.x, tid.y, 0));
    outDepth[tid.xy] = d;

    float2 uv = (float2(tid.xy) + 0.5) / renderSize;
    float4 clip = float4(uv.x * 2.0 - 1.0, 1.0 - uv.y * 2.0, d, 1.0);
    float4 world = mul(clip, invVPJittered);
    if (abs(world.w) < 1e-5) {
        // Reverse-Z sky pixels have depth 0 and inverse projection gives w=0
        // (point at infinity). Use a tiny positive depth to get the far-plane
        // direction so camera rotation still produces correct sky motion vectors.
        clip.z = max(d, 1e-3);
        world = mul(clip, invVPJittered);
    }
    if (abs(world.w) < 1e-7) {
        outMv[tid.xy] = float2(0.0, 0.0);
        return;
    }
    world /= world.w;

    float4 curClip = mul(world, curVP);
    float4 prevClip = mul(world, prevVP);
    if (abs(curClip.w) < 1e-7 || abs(prevClip.w) < 1e-7) {
        outMv[tid.xy] = float2(0.0, 0.0);
        return;
    }

    float2 curNdc = curClip.xy / curClip.w;
    float2 prevNdc = prevClip.xy / prevClip.w;
    // 官方约定：current -> previous，单位为渲染像素；屏幕空间 y 向下。
    float2 mv = (prevNdc - curNdc) * float2(0.5 * renderSize.x, -0.5 * renderSize.y);
    outMv[tid.xy] = mv;
}
)";

}  // namespace dx12mc
