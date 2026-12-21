#pragma once
// Verbatim HLSL shaders extracted from dx12_device.cpp (blit + frame-gen).

namespace dx12mc::dev {

// VS: 把 2D 位置直接作为 SV_Position 输出；texcoord 透传给 PS。
inline const char kBlitVS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "VS_OUT main(float2 pos : POSITION, float2 tc : TEXCOORD0) {\n"
    "    VS_OUT o;\n"
    "    o.pos = float4(pos, 0.0f, 1.0f);\n"
    "    o.tc = tc;\n"
    "    return o;\n"
    "}\n";

// PS: 对源纹理线性采样，输出到 backbuffer；GPU 光栅器自动处理格式转换。
// 注意：'sampler' 是 HLSL 保留字，不能作变量名；PS 单独编译，须自带 VS_OUT 定义。
inline const char kBlitPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "Texture2D<float4> srcTex : register(t0, space0);\n"
    "SamplerState blitSampler : register(s0, space0);\n"
    "float4 main(VS_OUT IN) : SV_Target {\n"
    "    return srcTex.Sample(blitSampler, IN.tc);\n"
    "}\n";

// PS: 锐化上采样（渲染缩放 < 100% 时使用）。以源像素尺寸做 5 抽头 unsharp mask，
// 抵消双线性放大带来的模糊。参数由根常量 b0 提供。
inline const char kBlitSharpenPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "Texture2D<float4> srcTex : register(t0, space0);\n"
    "SamplerState blitSampler : register(s0, space0);\n"
    "cbuffer BlitParams : register(b0, space0) {\n"
    "    float sharpness;\n"
    "    float2 texelSize;\n"
    "    float pad;\n"
    "};\n"
    "float4 main(VS_OUT IN) : SV_Target {\n"
    "    float4 c = srcTex.Sample(blitSampler, IN.tc);\n"
    "    float3 n = srcTex.Sample(blitSampler, IN.tc + float2(0.0, -texelSize.y)).rgb;\n"
    "    float3 s = srcTex.Sample(blitSampler, IN.tc + float2(0.0,  texelSize.y)).rgb;\n"
    "    float3 e = srcTex.Sample(blitSampler, IN.tc + float2( texelSize.x, 0.0)).rgb;\n"
    "    float3 w = srcTex.Sample(blitSampler, IN.tc + float2(-texelSize.x, 0.0)).rgb;\n"
    "    float3 blur = (n + s + e + w) * 0.25;\n"
    "    float3 diff = clamp((c.rgb - blur) * sharpness, -0.15, 0.15);\n"
    "    return float4(saturate(c.rgb + diff), c.a);\n"
    "}\n";

// 自研帧生成 PS：在上一真实帧 hist0 与当前真实帧 hist1 之间按运动矢量
// 重投影采样。静态 UI（两帧同位像素一致）稳定混合不参与扭曲；运动区域先用
// 当前帧 MV 分别向历史/当前方向采样，再对遮挡/不连续像素回退到最近真实帧，
// 避免简单屏幕空间 cross-fade 造成的拖影与闪动。
inline const char kFrameGenPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "Texture2D<float4> hist0 : register(t0, space0);\n"
    "Texture2D<float4> hist1 : register(t1, space0);\n"
    "Texture2D<float2> motionTex : register(t2, space0);\n"
    "SamplerState fgSampler : register(s0, space0);\n"
    "cbuffer FrameGenParams : register(b0, space0) {\n"
    "    float weight;\n"
    "    float hist0IsPrev;\n"
    "    float hasMotion;\n"
    "    float pad0;\n"
    "    float2 outSize;\n"
    "    float2 mvSize;\n"
    "};\n"
    "float4 main(VS_OUT IN) : SV_Target {\n"
    "    float2 uv = IN.tc;\n"
    "    float4 c0 = hist0.Sample(fgSampler, uv);\n"
    "    float4 c1 = hist1.Sample(fgSampler, uv);\n"
    "    float4 prevCol = hist0IsPrev > 0.5f ? c0 : c1;\n"
    "    float4 curCol = hist0IsPrev > 0.5f ? c1 : c0;\n"
    "    float3 sameDV = abs(c0.rgb - c1.rgb);\n"
    "    float sameDiff = max(sameDV.r, max(sameDV.g, sameDV.b));\n"
    "    float3 baseBlend = lerp(prevCol.rgb, curCol.rgb, weight);\n"
    "    // HUD/GUI/静态贴图：两帧几乎一致，按权重稳定混合，不能直接返回 c0\n"
    "    // （hist0 在奇偶帧分别是 prev/cur，会交替闪 1 个色阶）。\n"
    "    if (sameDiff < 0.012f) return float4(baseBlend, 1.0f);\n"
    "    // 统一 tie：t=0.5 永远取当前真实帧，避免奇偶帧在 prev/cur 间抖动。\n"
    "    float3 nearest = weight < 0.5f ? prevCol.rgb : curCol.rgb;\n"
    "    if (hasMotion < 0.5f) {\n"
    "        float3 d = abs(prevCol.rgb - curCol.rgb);\n"
    "        float diff = max(d.r, max(d.g, d.b));\n"
    "        float keep = saturate((diff - 0.05f) / 0.16f);\n"
    "        return float4(lerp(baseBlend, nearest, keep), 1.0f);\n"
    "    }\n"
    "    float2 mv = motionTex.Sample(fgSampler, uv).xy;\n"
    "    float2 invMv = 1.0f / max(mvSize, float2(1.0f, 1.0f));\n"
    "    float2 mvUV = mv * invMv;\n"
    "    // 无效/过大运动矢量（切镜头、NaN、越界）直接回退真实帧。\n"
    "    if (!(mv.x == mv.x) || !(mv.y == mv.y) || dot(mvUV, mvUV) > 0.36f) {\n"
    "        return float4(nearest, 1.0f);\n"
    "    }\n"
    "    float2 uvPrev = uv + weight * mvUV;\n"
    "    float2 uvCur = uv + (weight - 1.0f) * mvUV;\n"
    "    float4 pWarp = hist0IsPrev > 0.5f ? hist0.Sample(fgSampler, uvPrev)\n"
    "                                     : hist1.Sample(fgSampler, uvPrev);\n"
    "    float4 cWarp = hist0IsPrev > 0.5f ? hist1.Sample(fgSampler, uvCur)\n"
    "                                     : hist0.Sample(fgSampler, uvCur);\n"
    "    float3 wd = abs(pWarp.rgb - cWarp.rgb);\n"
    "    float warpDiff = max(wd.r, max(wd.g, wd.b));\n"
    "    // 运动补偿只有确实比同位采样更一致时才采用（UI/手部/动画贴图走同位路径）。\n"
    "    float useWarp = step(warpDiff + 0.015f, sameDiff);\n"
    "    float reject = saturate((warpDiff - 0.06f) / 0.18f);\n"
    "    float3 warped = lerp(pWarp.rgb, cWarp.rgb, weight);\n"
    "    float3 motionResult = lerp(warped, nearest, reject);\n"
    "    float sameKeep = saturate((sameDiff - 0.05f) / 0.16f);\n"
    "    float3 sameResult = lerp(baseBlend, nearest, sameKeep);\n"
    "    return float4(lerp(sameResult, motionResult, useWarp), 1.0f);\n"
    "}\n";

}  // namespace dx12mc::dev
