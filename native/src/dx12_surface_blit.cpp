#include "dx12_surface_internal.h"
#include "ngx_dlss_render.h"
#include "xess_render.h"

#include <cstdlib>

namespace dx12mc {

bool blitSurface(CommandContext* ctx, Dx12Surface* s, Dx12Object* srcTex,
    std::string& err) {
    if (!ctx || !ctx->commandList) {
        err = "no command list";
        return false;
    }
    if (!flushPendingEndRenderPass(ctx, err)) {
        return false;
    }
    if (!s || s->currentImageIndex < 0) {
        err = "no acquired back buffer";
        return false;
    }
    if (!ctx->listOpen) {
        err = "command list not open (call dx12BeginCommandList first)";
        return false;
    }
    // srcTex 为 null 时仅做纯红色 clear（无 copy），用于渲染循环自检。
    if (!srcTex || !srcTex->resource) {
        srcTex = nullptr;  // 标记为无源纹理，走纯 clear 路径
    }

    ID3D12Resource* dst = s->backBuffers[(size_t)s->currentImageIndex].Get();
    D3D12_CPU_DESCRIPTOR_HANDLE dstRtv = s->rtvHandles[(size_t)s->currentImageIndex];
    const D3D12_RESOURCE_STATES dstEndState = D3D12_RESOURCE_STATE_PRESENT;

    ID3D12GraphicsCommandList* cmd = ctx->commandList;
    // DLSS 超分输出（全分辨率）。非空时用它替代 srcTex 作为 blit 源。
    ID3D12Resource* dlssSrTex = nullptr;
    // XeSS 超分输出（全分辨率）。DLSS 不可用时作为替代源。
    ID3D12Resource* xessSrTex = nullptr;
    UINT w = s->width;
    UINT h = s->height;
    dbgLogDebug("blitSurface: cmd=%p dst=%p idx=%d w=%u h=%u srcTex=%p",
        (void*)cmd, (void*)dst, s->currentImageIndex, w, h, (void*)srcTex);

    // srcTex 为 null 时（首次/自检路径）：backbuffer 内容未定义（驱动常显示
    // 红/杂色），用纯黑 clear 兜底避免启动红屏，再回切 PRESENT/COMMON。
    if (!srcTex) {
        transitionTo(ctx, dst, D3D12_RESOURCE_STATE_COMMON, D3D12_RESOURCE_STATE_RENDER_TARGET);
        D3D12_CPU_DESCRIPTOR_HANDLE rtv = dstRtv;
        float black[4] = { 0.0f, 0.0f, 0.0f, 1.0f };
        cmd->ClearRenderTargetView(rtv, black, 0, nullptr);
        transitionTo(ctx, dst, D3D12_RESOURCE_STATE_RENDER_TARGET, dstEndState);
        s->lastBlitIndex = s->currentImageIndex;
        dbgLogDebug("blitSurface: srcTex=null — clear target to black");
        return true;
    }

    // DLSS 超分：低分辨率世界颜色 + 深度/相机运动矢量 → 全分辨率输出。
    // 成功后 dlssSrTex 非空，blit 改用它作为源，并跳过 CAS 锐化。
    // DLSS 未启用/不可用时尝试 XeSS（两者共用同一份深度与运动矢量捕获）。
    {
        std::string srErr;
        if (ngxDlssEvaluateSr(ctx, s, srcTex, &dlssSrTex, srErr)) {
            dbgLogDebug("blitSurface: DLSS SR output bound as blit source");
        } else {
            if (!srErr.empty()) {
                static std::string lastSrErr;
                if (srErr != lastSrErr) {
                    lastSrErr = srErr;
                    dbgLog("blitSurface: DLSS SR skipped: %s", srErr.c_str());
                }
            }
            std::string xessErr;
            if (xessEvaluateSr(ctx, s, srcTex, &xessSrTex, xessErr)) {
                dbgLogDebug("blitSurface: XeSS SR output bound as blit source");
            } else if (!xessErr.empty()) {
                static std::string lastXessErr;
                if (xessErr != lastXessErr) {
                    lastXessErr = xessErr;
                    dbgLog("blitSurface: XeSS SR skipped: %s", xessErr.c_str());
                }
            }
        }
    }

    // P22: Draw-based blit（全屏四边形）— 绕过 CopyTextureRegion 格式不兼容问题。
    // Fast path: when source and backbuffer match in dimensions/format/sample count
    // with no SR/CAS/RT/DLSS-G active, issue a direct CopyResource / CopyTextureRegion.
    {
        static const bool rtDemoEnabled = []() {
            const char* v = std::getenv("DX12_RT_DEMO");
            return v && v[0] == '1';
        }();
        int upscaleMode = 0;
        float upscaleSharpness = 0.0f;
        getBlitUpscaleParams(upscaleMode, upscaleSharpness);

        if (dlssSrTex == nullptr && xessSrTex == nullptr &&
            !rtDemoEnabled && !(upscaleMode == 1 && upscaleSharpness > 0.0f) &&
            !ngxDlssIsFgActive() && srcTex && srcTex->resource && dst) {
            const D3D12_RESOURCE_DESC srcDesc = srcTex->resource->GetDesc();
            const D3D12_RESOURCE_DESC dstDesc = dst->GetDesc();
            if (srcDesc.Width == w && srcDesc.Height == h &&
                srcDesc.Format == dstDesc.Format &&
                srcDesc.SampleDesc.Count == 1 && dstDesc.SampleDesc.Count == 1 &&
                srcDesc.DepthOrArraySize == 1) {
                D3D12_RESOURCE_BARRIER preBarriers[2];
                UINT preCount = 0;
                appendTransition(ctx, dst, D3D12_RESOURCE_STATE_COMMON,
                    D3D12_RESOURCE_STATE_COPY_DEST, preBarriers, preCount, 2);
                appendTransition(ctx, srcTex->resource.Get(), D3D12_RESOURCE_STATE_COMMON,
                    D3D12_RESOURCE_STATE_COPY_SOURCE, preBarriers, preCount, 2);
                if (preCount > 0) {
                    cmd->ResourceBarrier(preCount, preBarriers);
                }

                if (srcDesc.MipLevels == 1 && dstDesc.MipLevels == 1) {
                    cmd->CopyResource(dst, srcTex->resource.Get());
                } else {
                    D3D12_TEXTURE_COPY_LOCATION dstLoc{};
                    dstLoc.pResource = dst;
                    dstLoc.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
                    dstLoc.SubresourceIndex = 0;
                    D3D12_TEXTURE_COPY_LOCATION srcLoc{};
                    srcLoc.pResource = srcTex->resource.Get();
                    srcLoc.Type = D3D12_TEXTURE_COPY_TYPE_SUBRESOURCE_INDEX;
                    srcLoc.SubresourceIndex = 0;
                    cmd->CopyTextureRegion(&dstLoc, 0, 0, 0, &srcLoc, nullptr);
                }

                D3D12_RESOURCE_BARRIER postBarriers[2];
                UINT postCount = 0;
                appendTransition(ctx, dst, D3D12_RESOURCE_STATE_COPY_DEST,
                    dstEndState, postBarriers, postCount, 2);
                appendTransition(ctx, srcTex->resource.Get(), D3D12_RESOURCE_STATE_COPY_SOURCE,
                    D3D12_RESOURCE_STATE_COMMON, postBarriers, postCount, 2);
                if (postCount > 0) {
                    cmd->ResourceBarrier(postCount, postBarriers);
                }

                ngxDlssBindSoftwareFgMotion(ctx);
                s->lastBlitIndex = s->currentImageIndex;
                invalidateCommandStateCaches(ctx);
                return true;
            }
        }

        // P67：可见光追演示（默认关闭，DX12_RT_DEMO=1 开启）。
        // 演示已实机验证跑通；默认不占用渲染开销、不遮挡 UI。
        bool rtReady = false;
        if (rtDemoEnabled) {
            std::string rtErr;
            if (ensureDxrDemo(rtErr) && dxrDemoDispatch(cmd, nowMs() * 0.001, rtErr)) {
                rtReady = true;
            } else if (!rtErr.empty()) {
                static bool rtErrLogged = false;
                if (!rtErrLogged) {
                    rtErrLogged = true;
                    dbgLog("DXR demo: %s", rtErr.c_str());
                }
            }
            // dxrDemoDispatch 切换到了自己的描述符堆，必须恢复本帧 drawHeap，
            // 否则随后的 blit 根表绑定会落到错误的堆上。
            ID3D12DescriptorHeap* heaps[] = { deviceContextForJni().drawHeap.Get() };
            cmd->SetDescriptorHeaps(1, heaps);
        }

        // 1. PRESENT → RENDER_TARGET (batched with srcTex → PIXEL_SHADER_RESOURCE
        // when sampling srcTex directly instead of DLSS/XeSS SR output).
        {
            D3D12_RESOURCE_BARRIER preBarriers[2];
            UINT preCount = 0;
            appendTransition(ctx, dst, D3D12_RESOURCE_STATE_COMMON,
                D3D12_RESOURCE_STATE_RENDER_TARGET, preBarriers, preCount, 2);
            if (!dlssSrTex && !xessSrTex && srcTex && srcTex->resource) {
                appendTransition(ctx, srcTex->resource.Get(), D3D12_RESOURCE_STATE_COMMON,
                    D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE, preBarriers, preCount, 2);
            }
            if (preCount > 0) {
                cmd->ResourceBarrier(preCount, preBarriers);
            }
        }

        // 显式设置全屏 viewport/scissor：blit 依赖命令列表遗留状态不可靠，
        // 且后续 RT 小窗需要在此基础上缩放。
        D3D12_VIEWPORT fullVp{ 0.0f, 0.0f, (FLOAT)w, (FLOAT)h, 0.0f, 1.0f };
        D3D12_RECT fullRect{ 0, 0, (LONG)w, (LONG)h };
        cmd->RSSetViewports(1, &fullVp);
        cmd->RSSetScissorRects(1, &fullRect);

        // 2. 绑定 RTV 和根签名
        D3D12_CPU_DESCRIPTOR_HANDLE rtv = dstRtv;
        cmd->OMSetRenderTargets(1, &rtv, FALSE, nullptr);
        // 确保 blit 管线已初始化（首帧调用时 initBlitPipeline 尚未运行）
        const BlitPipeline* bp = getBlitPipeline();
        if (!bp) {
            std::string blitErr;
            initBlitPipeline(blitErr);
            if (!blitErr.empty()) {
                dbgLog("blitSurface: initBlitPipeline FAILED: %s", blitErr.c_str());
                err = "blitSurface: " + blitErr; return false;
            }
            bp = getBlitPipeline();
        }
        // 上采样：渲染缩放 < 100% 时按配置选择双线性 / CAS 锐化 PSO。
        // DLSS / XeSS 输出已是全分辨率，不能再叠加 CAS（会二次锐化并破坏时间稳定性）。
        bool sharpen = dlssSrTex == nullptr && xessSrTex == nullptr
            && upscaleMode == 1 && upscaleSharpness > 0.0f;
        cmd->SetGraphicsRootSignature(bp->rootSig.Get());
        cmd->SetPipelineState(sharpen ? bp->psoSharpen.Get() : bp->pso.Get());
        if (sharpen) {
            const D3D12_RESOURCE_DESC srcDesc = srcTex->resource->GetDesc();
            float params[4] = {
                upscaleSharpness,
                srcDesc.Width > 0 ? 1.0f / (float)srcDesc.Width : 0.0f,
                srcDesc.Height > 0 ? 1.0f / (float)srcDesc.Height : 0.0f,
                0.0f
            };
            cmd->SetGraphicsRoot32BitConstants(1, 4, params, 0);
        }
        if (getLogLevel() >= 3) {
            dbgLogDebug("blitSurface: set blit rootSig=%p pso=%p",
                (void*)bp->rootSig.Get(), (void*)bp->pso.Get());
        }

        // 3+4. 源纹理过渡 + SRV 分配 + 根描述符表绑定（一步完成）
        // DLSS / XeSS SR 输出是裸 ID3D12Resource（不在 Dx12Object 包装中），走 raw 绑定。
        if (dlssSrTex) {
            if (!blitBindRawTextureSRV(ctx, dlssSrTex, cmd, err)) {
                dbgLog("blitSurface: DLSS SR blitBindRawTextureSRV FAILED: %s", err.c_str());
                return false;
            }
        } else if (xessSrTex) {
            if (!blitBindRawTextureSRV(ctx, xessSrTex, cmd, err)) {
                dbgLog("blitSurface: XeSS SR blitBindRawTextureSRV FAILED: %s", err.c_str());
                return false;
            }
        } else if (!blitBindSourceTexture(ctx, srcTex, cmd, err)) {
            dbgLog("blitSurface: blitBindSourceTexture FAILED: %s", err.c_str());
            return false;
        }

        // 5. 绑定顶点/索引缓冲并绘制
        cmd->IASetVertexBuffers(0, 1, &bp->vbView);
        cmd->IASetIndexBuffer(&bp->ibView);
        if (getLogLevel() >= 3) {
            dbgLogDebug("blitSurface: drawIndexed inst=1 firstIdx=0 firstVert=0");
        }
        cmd->DrawIndexedInstanced(6, 1, 0, 0, 0);
        if (getLogLevel() >= 3) {
            dbgLogDebug("blitSurface: drawIndexed done");
        }

        // P67：右下角小窗展示光追结果（RT 纹理 -> blit 管线 -> backbuffer）。
        if (rtReady) {
            ID3D12Resource* rtTex = dxrDemoOutputTexture();
            const UINT margin = 12;
            UINT ow = w / 4;
            UINT oh = ow * 9 / 16;   // 与 512x288 输出同比例
            if (rtTex && ow >= 32 && oh >= 18 && ow + margin <= w && oh + margin <= h) {
                D3D12_VIEWPORT rtVp{};
                rtVp.TopLeftX = (FLOAT)(w - ow - margin);
                rtVp.TopLeftY = (FLOAT)(h - oh - margin);
                rtVp.Width = (FLOAT)ow;
                rtVp.Height = (FLOAT)oh;
                rtVp.MinDepth = 0.0f;
                rtVp.MaxDepth = 1.0f;
                D3D12_RECT rtRect{ (LONG)rtVp.TopLeftX, (LONG)rtVp.TopLeftY,
                                   (LONG)(rtVp.TopLeftX + (FLOAT)ow),
                                   (LONG)(rtVp.TopLeftY + (FLOAT)oh) };
                cmd->RSSetViewports(1, &rtVp);
                cmd->RSSetScissorRects(1, &rtRect);
                // 输出纹理已由 dxrDemoDispatch 置为 PIXEL_SHADER_RESOURCE，直接绑定。
                if (blitBindRawTextureSRV(ctx, rtTex, cmd, err)) {
                    cmd->DrawIndexedInstanced(6, 1, 0, 0, 0);
                } else {
                    dbgLog("blitSurface: RT overlay bind FAILED: %s", err.c_str());
                }
                // 恢复全屏视口，避免影响同 list 后续绘制。
                cmd->RSSetViewports(1, &fullVp);
                cmd->RSSetScissorRects(1, &fullRect);
            }
        }

        // DLSS-G：真实 backbuffer 已绘制完成（此时仍是 RENDER_TARGET）。
        // 复制到保留纹理后求值生成帧，并把待呈现条目交给渲染线程。
        {
            std::string fgErr;
            ngxDlssAfterBlit(ctx, s, fgErr);
            // 自研帧生成：把本帧捕获的深度/MV 绑定到当前命令槽位。
            ngxDlssBindSoftwareFgMotion(ctx);
        }

        // 6+7. Wave 2B: batch post-blit transitions into one ResourceBarrier call.
        D3D12_RESOURCE_BARRIER postBarriers[8];
        UINT postCount = 0;
        appendTransition(ctx, dst, D3D12_RESOURCE_STATE_COMMON,
            dstEndState, postBarriers, postCount, 8);
        if (srcTex && srcTex->resource) {
            appendTransition(ctx, srcTex->resource.Get(), D3D12_RESOURCE_STATE_COMMON,
                D3D12_RESOURCE_STATE_COMMON, postBarriers, postCount, 8);
        }
        if (dlssSrTex) {
            appendTransition(ctx, dlssSrTex, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                D3D12_RESOURCE_STATE_COMMON, postBarriers, postCount, 8);
        }
        if (xessSrTex) {
            appendTransition(ctx, xessSrTex, D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE,
                D3D12_RESOURCE_STATE_COMMON, postBarriers, postCount, 8);
        }
        if (postCount > 0) {
            cmd->ResourceBarrier(postCount, postBarriers);
        }
    }
    // P6 诊断：源纹理实际尺寸（仅 verbose 模式调用 GetDesc()）。
    if (getLogLevel() >= 3) {
        if (srcTex && srcTex->resource) {
            D3D12_RESOURCE_DESC srcDesc = srcTex->resource->GetDesc();
            bool srcWasWritten = ctx->colorTargetsWritten;
            dbgLogDebug("blitSurface: ctx=%p ctxW=%d src=%p -> backbuf=%ux%u",
                (void*)ctx, (int)ctx->colorTargetsWritten, (void*)srcTex, w, h);
            dbgLogDebug("blitSurface: src=%p srcW=%llu srcH=%llu fmt=%d wasWritten=%d -> backbuf=%ux%u",
                (void*)srcTex, (unsigned long long)srcDesc.Width,
                (unsigned long long)srcDesc.Height, (int)srcTex->dxgiFormat,
                (int)srcWasWritten, w, h);
        } else {
            dbgLogDebug("blitSurface: srcTex=null (pure red clear), no src diagnostic");
        }
    }
    // 记录本帧 blit 写入的 back buffer 下标（present 后 currentImageIndex=-1，
    // readback 必须用此值才能读到真实画面）。
    s->lastBlitIndex = s->currentImageIndex;
    invalidateCommandStateCaches(ctx);
    return true;
}

}  // namespace dx12mc
