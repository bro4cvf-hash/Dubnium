// DLSS SR 与 DLSS-G 求值实现。

#include "ngx_dlss_render_internal.h"

#include <algorithm>
#include <cstring>

namespace dx12mc {

// ---------------------------------------------------------------------------
// SR 求值
// ---------------------------------------------------------------------------

bool dlssEvaluateSrImpl(CommandContext* ctx, Dx12Surface* s, Dx12Object* colorTex,
    ID3D12Resource** outSrTex, std::string& err) {
    *outSrTex = nullptr;
    if (!gDlssCfg.srEnabled || !gDlssFrameActive) return false;
    // 能力位在 ProjectID + CUSTOM 组合下可能误报，这里只要求 NGX 已初始化，
    // 真正能否超分交给 CreateFeature 实测；实测失败会置 gDlssSrProbeFailed 停止重试。
    if (!ngxIsInitialized() || !ngxDlssIsSrAvailable()) return false;
    if (!ctx || !ctx->listOpen || !ctx->commandList || !s || !colorTex) {
        return false;
    }

    std::string prepErr;
    if (!dlssEnsureResources(ctx, s, prepErr)) {
        if (!prepErr.empty()) err = prepErr;
        return false;
    }

    if (!gDlssCapture.valid || gDlssCapture.slot != (int)ctx->currentListSlot
        || gDlssCapture.frameId != gDlssFrameCounter) {
        gDlssSrNeedsReset = true;
        err = "DLSS SR: no depth/MV capture for this frame";
        return false;
    }

    DlssSlotResources& sr = gDlssSlots[ctx->currentListSlot];
    if (!sr.dlssValid()) {
        gDlssSrNeedsReset = true;
        err = "DLSS SR: output resources not allocated";
        return false;
    }
    if (!dlssEnsureSrFeature(ctx, gDlssCapture.renderW, gDlssCapture.renderH,
            s->width, s->height, err)) {
        gDlssSrNeedsReset = true;
        return false;
    }

    transitionTextureTo(ctx, colorTex,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, sr.depth.Get(), D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, sr.mv.Get(), D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, sr.srOut.Get(), D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_UNORDERED_ACCESS);

    NVSDK_NGX_D3D12_DLSS_Eval_Params p{};
    p.Feature.pInColor = colorTex->resource.Get();
    p.Feature.pInOutput = sr.srOut.Get();
    p.pInDepth = sr.depth.Get();
    p.pInMotionVectors = sr.mv.Get();
    p.InJitterOffsetX = gDlssCapture.jitterPx;
    p.InJitterOffsetY = gDlssCapture.jitterPy;
    p.InRenderSubrectDimensions.Width = gDlssCapture.renderW;
    p.InRenderSubrectDimensions.Height = gDlssCapture.renderH;
    p.InReset = gDlssSrNeedsReset ? 1 : 0;
    p.InMVScaleX = 1.0f;
    p.InMVScaleY = 1.0f;

    NVSDK_NGX_Result r = NGX_D3D12_EVALUATE_DLSS_EXT(ctx->commandList,
        gDlssSrFeature, gDlssSrParams, &p);
    dlssRestoreDrawHeap(ctx);
    if (NVSDK_NGX_FAILED(r)) {
        static bool logged = false;
        if (!logged) {
            logged = true;
            dbgLog("DLSS SR: EvaluateFeature failed %s", dlssNgxResultText(r));
        }
        gDlssSrNeedsReset = true;
        err = std::string("DLSS SR: EvaluateFeature failed ") + dlssNgxResultText(r);
        return false;
    }

    gDlssSrNeedsReset = false;
    // NGX 求值后输出仍在 UAV；blit 在像素着色器中采样它，切到 PIXEL_SHADER_RESOURCE。
    transitionTo(ctx, sr.srOut.Get(), D3D12_RESOURCE_STATE_UNORDERED_ACCESS,
        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    *outSrTex = sr.srOut.Get();
    return true;
}

// ---------------------------------------------------------------------------
// DLSS-G 求值
// ---------------------------------------------------------------------------

static void fillFgOptParams(const DlssFrameCapture& c, int count, int index, bool reset,
    NVSDK_NGX_DLSSG_Opt_Eval_Params& o) {
    o.multiFrameCount = (unsigned)count;
    o.multiFrameIndex = (unsigned)index;

    std::memcpy(o.cameraViewToClip, c.proj, sizeof(o.cameraViewToClip));
    std::memcpy(o.clipToCameraView, c.invProj, sizeof(o.clipToCameraView));
    // clipToLensClip：无镜头畸变，单位矩阵。
    std::memset(o.clipToLensClip, 0, sizeof(o.clipToLensClip));
    o.clipToLensClip[0][0] = o.clipToLensClip[1][1] = 1.0f;
    o.clipToLensClip[2][2] = o.clipToLensClip[3][3] = 1.0f;

    // 行向量约定：clip_prev = clip_cur * invVP_cur * VP_prev
    dlssMulMat(c.invViewProj, c.prevViewProj, &o.clipToPrevClip[0][0]);
    dlssMulMat(c.prevInvViewProj, c.viewProj, &o.prevClipToClip[0][0]);

    o.jitterOffset[0] = (c.renderW > 0) ? (2.0f * c.jitterPx / (float)c.renderW) : 0.0f;
    o.jitterOffset[1] = (c.renderH > 0) ? (-2.0f * c.jitterPy / (float)c.renderH) : 0.0f;
    o.mvecScale[0] = 1.0f;
    o.mvecScale[1] = 1.0f;
    o.cameraPinholeOffset[0] = 0.0f;
    o.cameraPinholeOffset[1] = 0.0f;
    std::memcpy(o.cameraPos, c.cameraPos, sizeof(o.cameraPos));
    std::memcpy(o.cameraUp, c.cameraUp, sizeof(o.cameraUp));
    std::memcpy(o.cameraRight, c.cameraRight, sizeof(o.cameraRight));
    std::memcpy(o.cameraFwd, c.cameraFwd, sizeof(o.cameraFwd));
    o.cameraNear = c.cameraNear;
    o.cameraFar = c.cameraFar;
    o.cameraFOV = c.cameraFov;
    o.cameraAspectRatio = c.cameraAspect;
    o.colorBuffersHDR = false;
    o.depthInverted = true;
    o.cameraMotionIncluded = true;
    // 多帧生成时只有 index=1 需要 reset；后续索引必须沿用同一批输入。
    o.reset = reset;
    o.automodeOverrideReset = false;
    o.notRenderingGameFrames = gDlssNotRenderingGameFrames;
    o.orthoProjection = false;
    // 0 是静止/天空像素的合法运动矢量值，不能拿来做“无效值”哨兵。
    o.motionVectorsInvalidValue = 3.402823466e+38f;
    o.motionVectorsDilated = false;
    o.menuDetectionEnabled = false;
}

bool dlssAfterBlitImpl(CommandContext* ctx, Dx12Surface* s,
    ID3D12Resource* realSource, std::string& err) {
    if (!gDlssCfg.fgEnabled || !gDlssFrameActive) return false;
    if (!ngxIsInitialized() || !ngxDlssIsFgAvailable()) return false;
    if (!ctx || !ctx->listOpen || !ctx->commandList || !s) return false;
    if (!realSource && s->currentImageIndex < 0) return false;

    if (gDlssNotRenderingGameFrames) {
        gDlssFgNeedsReset = true;
        return false;
    }

    std::string prepErr;
    if (!dlssEnsureResources(ctx, s, prepErr)) {
        if (!prepErr.empty()) err = prepErr;
        return false;
    }

    if (!gDlssCapture.valid || gDlssCapture.slot != (int)ctx->currentListSlot
        || gDlssCapture.frameId != gDlssFrameCounter) {
        gDlssFgNeedsReset = true;
        err = "DLSS-G: no depth/MV capture for this frame";
        return false;
    }

    DlssSlotResources& sr = gDlssSlots[ctx->currentListSlot];
    if (!dlssEnsureFgFeature(ctx, gDlssCapture.renderW, gDlssCapture.renderH,
            s->width, s->height, err)) {
        gDlssFgNeedsReset = true;
        return false;
    }

    const int requested = std::max(1, std::min(gDlssCfg.fgFrames, kMaxDlssFrames));
    const int count = std::max(1, std::min<int>(requested, (int)gDlssFgMaxFrames));
    static int lastReq = -1, lastCount = -1;
    if (requested != lastReq || count != lastCount) {
        lastReq = requested;
        lastCount = count;
        dbgLog("DLSS-G: requested=%d frames, driver max=%u -> evaluating %d generated frame(s)",
            requested, gDlssFgMaxFrames, count);
    }

    // 重置时 DLSS-G 输出的“生成帧”只是输入帧的拷贝，生成多张会得到重复画面。
    // 指南允许在重置帧把 MultiFrameCount 改成 1（帧对之间可改变），因此只求值
    // 一张生成帧，下一帧恢复正常数量。
    const int evalCount = gDlssFgNeedsReset ? 1 : count;

    // 真实 backbuffer（或 W7-C offscreen target）-> 保留纹理。源当前是 RENDER_TARGET。
    ID3D12Resource* bb = realSource ? realSource : s->backBuffers[(size_t)s->currentImageIndex].Get();
    transitionTo(ctx, bb, D3D12_RESOURCE_STATE_RENDER_TARGET,
        D3D12_RESOURCE_STATE_COPY_SOURCE);
    transitionTo(ctx, sr.real.Get(), D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_COPY_DEST);
    ctx->commandList->CopyResource(sr.real.Get(), bb);
    transitionTo(ctx, bb, D3D12_RESOURCE_STATE_COPY_SOURCE,
        D3D12_RESOURCE_STATE_RENDER_TARGET);

    transitionTo(ctx, sr.real.Get(), D3D12_RESOURCE_STATE_COPY_DEST,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, sr.depth.Get(), D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, sr.mv.Get(), D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);

    NVSDK_NGX_D3D12_DLSSG_Eval_Params eval{};
    eval.pBackbuffer = sr.real.Get();
    eval.pDepth = sr.depth.Get();
    eval.pMVecs = sr.mv.Get();
    eval.pOutputRealFrame = nullptr;
    eval.pOutputDisableInterpolation = nullptr;

    for (int i = 0; i < evalCount; ++i) {
        transitionTo(ctx, sr.gen[i].Get(), D3D12_RESOURCE_STATE_COMMON,
            D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        eval.pOutputInterpFrame = sr.gen[i].Get();

        NVSDK_NGX_DLSSG_Opt_Eval_Params opt{};
        fillFgOptParams(gDlssCapture, evalCount, i + 1, i == 0 && gDlssFgNeedsReset, opt);
        NVSDK_NGX_Result r = NGX_D3D12_EVALUATE_DLSSG(ctx->commandList,
            gDlssFgFeature, gDlssFgParams, &eval, &opt);
        dlssRestoreDrawHeap(ctx);
        if (NVSDK_NGX_FAILED(r)) {
            static bool logged = false;
            if (!logged) {
                logged = true;
                dbgLog("DLSS-G: EvaluateFeature failed %s (index %d/%d)",
                    dlssNgxResultText(r), i + 1, evalCount);
            }
            gDlssFgNeedsReset = true;
            err = std::string("DLSS-G: EvaluateFeature failed ") + dlssNgxResultText(r);
            return false;
        }
    }

    gDlssFgNeedsReset = false;

    DlssPendingFrame pending;
    pending.key = ctx->fenceValue + 1;
    pending.surface = s;
    pending.slot = (int)ctx->currentListSlot;
    pending.count = evalCount;
    pending.frameId = gDlssFrameCounter;
    {
        std::lock_guard<std::mutex> lk(gDlssPendingMtx);
        gDlssPending.push_back(pending);
        gDlssPendingNonEmpty.store(true, std::memory_order_release);
    }

    static bool logged = false;
    if (!logged) {
        logged = true;
        dbgLog("DLSS-G: evaluated %d generated frame(s)", evalCount);
    }
    return true;
}

}  // namespace dx12mc
