#pragma once
// AMD FidelityFX FSR 1.0 (EASU + RCAS) shaders (SM 5.1) and 2-pass blit helper.
// Header-only to avoid CMakeLists.txt changes; compatible with FL 11_0 / GCN+.

namespace dx12mc::dev {

// PS: AMD FSR 1.0 EASU (Edge-Adaptive Spatial Upsampling, 12-tap cross+corner).
// Uses integer Load with clamped coords for deterministic SM 5.1 behavior on all GPUs.
inline const char kBlitFsrEasuPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "Texture2D<float4> srcTex : register(t0, space0);\n"
    "SamplerState blitSampler : register(s0, space0);\n"
    "cbuffer BlitParams : register(b0, space0) {\n"
    "    float sharpness;\n"
    "    float invSrcW;\n"
    "    float invSrcH;\n"
    "    float invDstW;\n"
    "    float invDstH;\n"
    "    float srcW;\n"
    "    float srcH;\n"
    "    float dstW;\n"
    "};\n"
    "float3 fsrLoad(int2 p, int2 maxP) {\n"
    "    return srcTex.Load(int3(clamp(p, int2(0, 0), maxP), 0)).rgb;\n"
    "}\n"
    "float fsrLuma(float3 c) { return c.b * 0.5f + c.r * 0.5f + c.g; }\n"
    "void fsrEasuSet(inout float2 dir, inout float len, float2 pp, bool biS, bool biT,\n"
    "                bool biU, bool biV, float lA, float lB, float lC, float lD, float lE) {\n"
    "    float w = 0.0f;\n"
    "    if (biS) w = (1.0f - pp.x) * (1.0f - pp.y);\n"
    "    if (biT) w = pp.x * (1.0f - pp.y);\n"
    "    if (biU) w = (1.0f - pp.x) * pp.y;\n"
    "    if (biV) w = pp.x * pp.y;\n"
    "    float dc = lD - lC;\n"
    "    float cb = lC - lB;\n"
    "    float lenX = max(max(abs(dc), abs(cb)), 1e-5f);\n"
    "    float dirX = lD - lB;\n"
    "    dir.x += dirX * w;\n"
    "    lenX = saturate(abs(dirX) / lenX);\n"
    "    lenX *= lenX;\n"
    "    len += lenX * w;\n"
    "    float ec = lE - lC;\n"
    "    float ca = lC - lA;\n"
    "    float lenY = max(max(abs(ec), abs(ca)), 1e-5f);\n"
    "    float dirY = lE - lA;\n"
    "    dir.y += dirY * w;\n"
    "    lenY = saturate(abs(dirY) / lenY);\n"
    "    lenY *= lenY;\n"
    "    len += lenY * w;\n"
    "}\n"
    "void fsrEasuTap(inout float3 aC, inout float aW, float2 off, float2 dir,\n"
    "                float2 len2, float lob, float clp, float3 c) {\n"
    "    float2 v;\n"
    "    v.x = off.x * dir.x + off.y * dir.y;\n"
    "    v.y = off.x * (-dir.y) + off.y * dir.x;\n"
    "    v *= len2;\n"
    "    float d2 = min(dot(v, v), clp);\n"
    "    float wB = 0.4f * d2 - 1.0f;\n"
    "    float wA = lob * d2 - 1.0f;\n"
    "    wB *= wB;\n"
    "    wA *= wA;\n"
    "    wB = 1.5625f * wB - 0.5625f;\n"
    "    float w = wB * wA;\n"
    "    aC += c * w;\n"
    "    aW += w;\n"
    "}\n"
    "float4 main(VS_OUT IN) : SV_Target {\n"
    "    float2 srcSize = max(float2(srcW, srcH), float2(1.0f, 1.0f));\n"
    "    int2 maxP = int2(srcSize) - int2(1, 1);\n"
    "    float2 pp = IN.tc * srcSize - 0.5f;\n"
    "    float2 fp = floor(pp);\n"
    "    pp -= fp;\n"
    "    int2 p0 = int2(fp);\n"
    "    float3 b = fsrLoad(p0 + int2( 0, -1), maxP);\n"
    "    float3 c = fsrLoad(p0 + int2( 1, -1), maxP);\n"
    "    float3 e = fsrLoad(p0 + int2(-1,  0), maxP);\n"
    "    float4 f4 = srcTex.Load(int3(clamp(p0, int2(0, 0), maxP), 0));\n"
    "    float3 f = f4.rgb;\n"
    "    float3 g = fsrLoad(p0 + int2( 1,  0), maxP);\n"
    "    float3 h = fsrLoad(p0 + int2( 2,  0), maxP);\n"
    "    float3 i = fsrLoad(p0 + int2(-1,  1), maxP);\n"
    "    float3 j = fsrLoad(p0 + int2( 0,  1), maxP);\n"
    "    float3 k = fsrLoad(p0 + int2( 1,  1), maxP);\n"
    "    float3 l = fsrLoad(p0 + int2( 2,  1), maxP);\n"
    "    float3 n = fsrLoad(p0 + int2( 0,  2), maxP);\n"
    "    float3 o = fsrLoad(p0 + int2( 1,  2), maxP);\n"
    "    float2 dir = float2(0.0f, 0.0f);\n"
    "    float len = 0.0f;\n"
    "    float bL = fsrLuma(b), cL = fsrLuma(c), eL = fsrLuma(e), fL = fsrLuma(f);\n"
    "    float gL = fsrLuma(g), hL = fsrLuma(h), iL = fsrLuma(i), jL = fsrLuma(j);\n"
    "    float kL = fsrLuma(k), lL = fsrLuma(l), nL = fsrLuma(n), oL = fsrLuma(o);\n"
    "    fsrEasuSet(dir, len, pp, true, false, false, false, bL, eL, fL, gL, jL);\n"
    "    fsrEasuSet(dir, len, pp, false, true, false, false, cL, fL, gL, hL, kL);\n"
    "    fsrEasuSet(dir, len, pp, false, false, true, false, fL, iL, jL, kL, nL);\n"
    "    fsrEasuSet(dir, len, pp, false, false, false, true, gL, jL, kL, lL, oL);\n"
    "    float2 dir2 = dir * dir;\n"
    "    float dirR = dir2.x + dir2.y;\n"
    "    if (dirR < (1.0f / 32768.0f)) {\n"
    "        dir = float2(1.0f, 0.0f);\n"
    "    } else {\n"
    "        dir *= rsqrt(max(dirR, 1e-6f));\n"
    "    }\n"
    "    len = len * 0.5f;\n"
    "    len *= len;\n"
    "    float stretch = (dir.x * dir.x + dir.y * dir.y) / max(max(abs(dir.x), abs(dir.y)), 1e-5f);\n"
    "    float2 len2 = float2(1.0f + (stretch - 1.0f) * len, 1.0f - 0.5f * len);\n"
    "    float lob = 0.5f + ((0.25f - 0.04f) - 0.5f) * len;\n"
    "    float clp = 1.0f / max(lob, 1e-5f);\n"
    "    float3 aC = float3(0.0f, 0.0f, 0.0f);\n"
    "    float aW = 0.0f;\n"
    "    fsrEasuTap(aC, aW, float2( 0.0f, -1.0f) - pp, dir, len2, lob, clp, b);\n"
    "    fsrEasuTap(aC, aW, float2( 1.0f, -1.0f) - pp, dir, len2, lob, clp, c);\n"
    "    fsrEasuTap(aC, aW, float2(-1.0f,  0.0f) - pp, dir, len2, lob, clp, e);\n"
    "    fsrEasuTap(aC, aW, float2( 0.0f,  0.0f) - pp, dir, len2, lob, clp, f);\n"
    "    fsrEasuTap(aC, aW, float2( 1.0f,  0.0f) - pp, dir, len2, lob, clp, g);\n"
    "    fsrEasuTap(aC, aW, float2( 2.0f,  0.0f) - pp, dir, len2, lob, clp, h);\n"
    "    fsrEasuTap(aC, aW, float2(-1.0f,  1.0f) - pp, dir, len2, lob, clp, i);\n"
    "    fsrEasuTap(aC, aW, float2( 0.0f,  1.0f) - pp, dir, len2, lob, clp, j);\n"
    "    fsrEasuTap(aC, aW, float2( 1.0f,  1.0f) - pp, dir, len2, lob, clp, k);\n"
    "    fsrEasuTap(aC, aW, float2( 2.0f,  1.0f) - pp, dir, len2, lob, clp, l);\n"
    "    fsrEasuTap(aC, aW, float2( 0.0f,  2.0f) - pp, dir, len2, lob, clp, n);\n"
    "    fsrEasuTap(aC, aW, float2( 1.0f,  2.0f) - pp, dir, len2, lob, clp, o);\n"
    "    float3 min4 = min(min(f, g), min(j, k));\n"
    "    float3 max4 = max(max(f, g), max(j, k));\n"
    "    float3 col = clamp(aC / max(aW, 1e-5f), min4, max4);\n"
    "    return float4(saturate(col), f4.a);\n"
    "}\n";

// PS: AMD FSR 1.0 RCAS (Robust Contrast-Adaptive Sharpening, 5-tap cross).
inline const char kBlitFsrRcasPS[] =
    "struct VS_OUT { float4 pos : SV_Position; float2 tc : TEXCOORD0; };\n"
    "Texture2D<float4> srcTex : register(t0, space0);\n"
    "SamplerState blitSampler : register(s0, space0);\n"
    "cbuffer BlitParams : register(b0, space0) {\n"
    "    float sharpness;\n"
    "    float invSrcW;\n"
    "    float invSrcH;\n"
    "    float invDstW;\n"
    "    float invDstH;\n"
    "    float srcW;\n"
    "    float srcH;\n"
    "    float dstW;\n"
    "};\n"
    "float3 rcasLoad(int2 p, int2 maxP) {\n"
    "    return srcTex.Load(int3(clamp(p, int2(0, 0), maxP), 0)).rgb;\n"
    "}\n"
    "float rcasLuma(float3 c) { return c.b * 0.5f + c.r * 0.5f + c.g; }\n"
    "float4 main(VS_OUT IN) : SV_Target {\n"
    "    float2 inSize = max(float2(srcW, srcH), float2(1.0f, 1.0f));\n"
    "    int2 maxP = int2(inSize) - int2(1, 1);\n"
    "    int2 sp = clamp(int2(floor(IN.tc * inSize)), int2(0, 0), maxP);\n"
    "    float3 b = rcasLoad(sp + int2( 0, -1), maxP);\n"
    "    float3 d = rcasLoad(sp + int2(-1,  0), maxP);\n"
    "    float4 e4 = srcTex.Load(int3(sp, 0));\n"
    "    float3 e = e4.rgb;\n"
    "    float3 f = rcasLoad(sp + int2( 1,  0), maxP);\n"
    "    float3 h = rcasLoad(sp + int2( 0,  1), maxP);\n"
    "    float bL = rcasLuma(b), dL = rcasLuma(d), eL = rcasLuma(e);\n"
    "    float fL = rcasLuma(f), hL = rcasLuma(h);\n"
    "    float mnL = min(min(bL, dL), min(min(fL, hL), eL));\n"
    "    float mxL = max(max(bL, dL), max(max(fL, hL), eL));\n"
    "    float nz = 0.25f * (bL + dL + fL + hL) - eL;\n"
    "    nz = saturate(abs(nz) / max(mxL - mnL, 1e-5f));\n"
    "    nz = -0.5f * nz + 1.0f;\n"
    "    float3 mn4 = min(min(b, d), min(f, h));\n"
    "    float3 mx4 = max(max(b, d), max(f, h));\n"
    "    float3 mn4R = min(mn4, e);\n"
    "    float3 mx4R = max(mx4, e);\n"
    "    float3 hitMin = mn4R / max(4.0f * mx4R, 1e-5f);\n"
    "    float3 hitMax = (1.0f - mx4R) / min(4.0f * mn4R - 4.0f, -1e-5f);\n"
    "    float3 lobeRGB = max(-hitMin, hitMax);\n"
    "    float lobe = max(-0.1875f, min(max(lobeRGB.r, max(lobeRGB.g, lobeRGB.b)), 0.0f));\n"
    "    lobe *= saturate(sharpness) * nz;\n"
    "    float rcpL = 1.0f / max(4.0f * lobe + 1.0f, 1e-5f);\n"
    "    float3 col = (lobe * (b + d + f + h) + e) * rcpL;\n"
    "    return float4(saturate(col), e4.a);\n"
    "}\n";

}  // namespace dx12mc::dev

namespace dx12mc {

inline bool ensureFsrTemp(ID3D12Device* device, const BlitPipeline* bp,
                          UINT w, UINT h, DXGI_FORMAT fmt) {
    if (!device || !bp || w == 0 || h == 0) return false;
    if (bp->fsrTemp && bp->fsrTempRtvHeap &&
        bp->fsrTempW == w && bp->fsrTempH == h && bp->fsrTempFmt == fmt) {
        return true;
    }
    if (!bp->fsrTempRtvHeap) {
        D3D12_DESCRIPTOR_HEAP_DESC hd{};
        hd.Type = D3D12_DESCRIPTOR_HEAP_TYPE_RTV;
        hd.NumDescriptors = 1;
        hd.Flags = D3D12_DESCRIPTOR_HEAP_FLAG_NONE;
        if (FAILED(device->CreateDescriptorHeap(&hd, IID_PPV_ARGS(&bp->fsrTempRtvHeap)))) {
            return false;
        }
        bp->fsrTempRtv = bp->fsrTempRtvHeap->GetCPUDescriptorHandleForHeapStart();
    }
    D3D12_HEAP_PROPERTIES hp{};
    hp.Type = D3D12_HEAP_TYPE_DEFAULT;
    D3D12_RESOURCE_DESC rd{};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    rd.Width = w;
    rd.Height = h;
    rd.DepthOrArraySize = 1;
    rd.MipLevels = 1;
    rd.Format = fmt;
    rd.SampleDesc.Count = 1;
    rd.Layout = D3D12_TEXTURE_LAYOUT_UNKNOWN;
    rd.Flags = D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET;
    ComPtr<ID3D12Resource> res;
    if (FAILED(device->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_NONE, &rd,
            D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&res)))) {
        return false;
    }
    device->CreateRenderTargetView(res.Get(), nullptr, bp->fsrTempRtv);
    bp->fsrTemp = std::move(res);
    bp->fsrTempW = w;
    bp->fsrTempH = h;
    bp->fsrTempFmt = fmt;
    return true;
}

inline void fillBlitParams(float out[8], float sharpness, UINT srcW, UINT srcH, UINT dstW, UINT dstH) {
    out[0] = sharpness;
    out[1] = srcW > 0 ? 1.0f / (float)srcW : 0.0f;
    out[2] = srcH > 0 ? 1.0f / (float)srcH : 0.0f;
    out[3] = dstW > 0 ? 1.0f / (float)dstW : 0.0f;
    out[4] = dstH > 0 ? 1.0f / (float)dstH : 0.0f;
    out[5] = (float)srcW;
    out[6] = (float)srcH;
    out[7] = (float)dstW;
}

inline bool blitDrawUpscaleImpl(CommandContext* ctx, ID3D12Device* device,
    const BlitPipeline* bp, ID3D12GraphicsCommandList* cmd,
    Dx12Object* srcTex, ID3D12Resource* rawSrc,
    D3D12_CPU_DESCRIPTOR_HANDLE dstRtv, UINT dstW, UINT dstH,
    bool allowCustomUpscale, int upscaleMode, float upscaleSharpness,
    std::string& err) {
    cmd->SetGraphicsRootSignature(bp->rootSig.Get());
    cmd->IASetVertexBuffers(0, 1, &bp->vbView);
    cmd->IASetIndexBuffer(&bp->ibView);

    auto bindSrc = [&]() -> bool {
        if (rawSrc) return blitBindRawTextureSRV(ctx, rawSrc, cmd, err);
        return blitBindSourceTexture(ctx, srcTex, cmd, err);
    };

    if (allowCustomUpscale && upscaleMode == 2 && srcTex && srcTex->resource) {
        const D3D12_RESOURCE_DESC sd = srcTex->resource->GetDesc();
        const UINT srcW = (UINT)sd.Width;
        const UINT srcH = sd.Height;
        float params[8];
        if (srcW == dstW && srcH == dstH) {
            fillBlitParams(params, upscaleSharpness, srcW, srcH, dstW, dstH);
            cmd->SetPipelineState(bp->psoFsrRcas.Get());
            cmd->SetGraphicsRoot32BitConstants(1, 8, params, 0);
            if (!bindSrc()) return false;
            cmd->DrawIndexedInstanced(6, 1, 0, 0, 0);
            return true;
        }
        if (upscaleSharpness > 0.0f &&
            ensureFsrTemp(device, bp, dstW, dstH, DXGI_FORMAT_R8G8B8A8_UNORM)) {
            D3D12_RESOURCE_BARRIER b{};
            b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b.Transition.pResource = bp->fsrTemp.Get();
            b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b.Transition.StateBefore = D3D12_RESOURCE_STATE_COMMON;
            b.Transition.StateAfter = D3D12_RESOURCE_STATE_RENDER_TARGET;
            cmd->ResourceBarrier(1, &b);

            cmd->OMSetRenderTargets(1, &bp->fsrTempRtv, FALSE, nullptr);
            fillBlitParams(params, upscaleSharpness, srcW, srcH, dstW, dstH);
            cmd->SetPipelineState(bp->psoFsrEasu.Get());
            cmd->SetGraphicsRoot32BitConstants(1, 8, params, 0);
            if (!bindSrc()) return false;
            cmd->DrawIndexedInstanced(6, 1, 0, 0, 0);

            b.Transition.StateBefore = D3D12_RESOURCE_STATE_RENDER_TARGET;
            b.Transition.StateAfter = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
            cmd->ResourceBarrier(1, &b);

            cmd->OMSetRenderTargets(1, &dstRtv, FALSE, nullptr);
            fillBlitParams(params, upscaleSharpness, dstW, dstH, dstW, dstH);
            cmd->SetPipelineState(bp->psoFsrRcas.Get());
            cmd->SetGraphicsRoot32BitConstants(1, 8, params, 0);
            if (!blitBindRawTextureSRV(ctx, bp->fsrTemp.Get(), cmd, err)) return false;
            cmd->DrawIndexedInstanced(6, 1, 0, 0, 0);

            b.Transition.StateBefore = D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
            b.Transition.StateAfter = D3D12_RESOURCE_STATE_COMMON;
            cmd->ResourceBarrier(1, &b);
            return true;
        }
        fillBlitParams(params, upscaleSharpness, srcW, srcH, dstW, dstH);
        cmd->SetPipelineState(bp->psoFsrEasu.Get());
        cmd->SetGraphicsRoot32BitConstants(1, 8, params, 0);
        if (!bindSrc()) return false;
        cmd->DrawIndexedInstanced(6, 1, 0, 0, 0);
        return true;
    }

    const bool sharpen = allowCustomUpscale && upscaleMode == 1 && upscaleSharpness > 0.0f;
    cmd->SetPipelineState(sharpen ? bp->psoSharpen.Get() : bp->pso.Get());
    if (sharpen && srcTex && srcTex->resource) {
        const D3D12_RESOURCE_DESC srcDesc = srcTex->resource->GetDesc();
        float params[8];
        fillBlitParams(params, upscaleSharpness, (UINT)srcDesc.Width, srcDesc.Height, dstW, dstH);
        cmd->SetGraphicsRoot32BitConstants(1, 8, params, 0);
    }
    if (!bindSrc()) return false;
    cmd->DrawIndexedInstanced(6, 1, 0, 0, 0);
    return true;
}

}  // namespace dx12mc
