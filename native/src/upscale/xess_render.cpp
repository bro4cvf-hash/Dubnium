// Intel XeSS 超分（XeSS-SR）实现。
//
// 资源与数据流：
//   1. Java 侧每帧在世界渲染完成后调用统一的捕获入口（ngx_dlss_render.cpp），
//      生成渲染分辨率的深度与相机运动矢量。
//   2. 最终 blit 前调用 xessEvaluateSr：以低分辨率主颜色 + 深度 + 运动矢量
//      调用 xessD3D12Execute，输出全分辨率纹理；blit 改用它作为源。
//   3. 输出纹理按命令列表槽位（3 个）复用，避免与 3 帧飞行冲突。
//
// 注意：XeSS 只做超分，不做帧生成。帧生成仍由 DLSS-G 或自研插值负责。

#include "xess_render_internal.h"

#include <algorithm>
#include <mutex>
#include <string>

#include "ngx_dlss_render.h"

namespace dx12mc {

// ---------------------------------------------------------------------------
// 公开 API
// ---------------------------------------------------------------------------

void xessSetConfig(const XessConfig& cfg) {
    XessConfig next = cfg;
    next.quality = std::max(0, std::min(4, next.quality));

    bool changed = false;
    {
        std::lock_guard<std::mutex> lk(gXessMtx);
        changed = next.enabled != gXessCfg.enabled || next.quality != gXessCfg.quality;
        gXessCfg = next;
        if (changed) gXessNeedsReset = true;
    }
    // 捕获管线需要知道是否还要每帧生成深度/运动矢量（XeSS 独立于 NGX）。
    ngxDlssSetExternalCapture(next.enabled);
    if (changed) {
        dbgLog("XeSS config: enabled=%d quality=%d", (int)next.enabled, next.quality);
    }
}

bool xessIsAvailable() {
    if (!xessEnsureLibrary()) return false;
    if (gXessContext) return true;
    if (gXessContextCreateFailed) return false;

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;

    std::lock_guard<std::mutex> lk(gXessMtx);
    if (gXessContext) return true;
    if (gXessContextCreateFailed) return false;
    xess_context_handle_t ctx = nullptr;
    xess_result_t r = gXessApi.createContext(dc.device.Get(), &ctx);
    if (r != XESS_RESULT_SUCCESS || !ctx) {
        gXessContextCreateFailed = true;
        gXessStatus = std::string("XeSS: 设备不可用（") + xessResultText(r) + "）";
        dbgLog("XeSS: availability probe failed: %s", xessResultText(r).c_str());
        return false;
    }
    gXessContext = ctx;
    if (gXessApi.setLoggingCallback) {
        gXessApi.setLoggingCallback(gXessContext, XESS_LOGGING_LEVEL_WARNING, xessLogCallback);
    }
    gXessStatus = "XeSS: 已就绪（首次启用时初始化）";
    dbgLog("XeSS: context created");
    return true;
}

bool xessIsActive() {
    std::lock_guard<std::mutex> lk(gXessMtx);
    return gXessCfg.enabled && gXessInitialized && gXessContext != nullptr;
}

void xessReset() {
    std::lock_guard<std::mutex> lk(gXessMtx);
    gXessNeedsReset = true;
}

bool xessEvaluateSr(CommandContext* ctx, Dx12Surface* s, Dx12Object* colorTex,
    ID3D12Resource** outSrTex, std::string& err) {
    *outSrTex = nullptr;
    {
        std::lock_guard<std::mutex> lk(gXessMtx);
        if (!gXessCfg.enabled) return false;
    }
    if (!ctx || !ctx->listOpen || !ctx->commandList || !s || !colorTex
        || !colorTex->resource) {
        return false;
    }

    // 捕获资源由统一管线管理；首次调用会创建纹理（本帧无数据，下一帧生效）。
    std::string capErr;
    if (!ngxDlssEnsureCaptureResources(ctx, capErr)) {
        if (!capErr.empty()) err = capErr;
        return false;
    }

    NgxDlssCapturedInputs in;
    if (!ngxDlssGetCapturedInputs(ctx, in)) {
        std::lock_guard<std::mutex> lk(gXessMtx);
        gXessNeedsReset = true;
        err = "XeSS: no depth/MV capture for this frame";
        return false;
    }

    if (!xessEnsureLibrary()) {
        std::lock_guard<std::mutex> lk(gXessMtx);
        err = gXessStatus;
        return false;
    }
    if (!xessEnsureContext(s->width, s->height, err)) {
        return false;
    }

    const D3D12_RESOURCE_DESC colorDesc = colorTex->resource->GetDesc();
    if (!xessEnsureOutputs(colorDesc.Format, s->width, s->height, err)) {
        return false;
    }

    XessOutputTexture& o = gXessOutputs[ctx->currentListSlot];
    transitionTextureTo(ctx, colorTex,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, in.depth, D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, in.mv, D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
    transitionTo(ctx, o.tex.Get(), D3D12_RESOURCE_STATE_COMMON,
        D3D12_RESOURCE_STATE_UNORDERED_ACCESS);

    xess_d3d12_execute_params_t p{};
    p.pColorTexture = colorTex->resource.Get();
    p.pVelocityTexture = in.mv;
    p.pDepthTexture = in.depth;
    p.pOutputTexture = o.tex.Get();
    p.jitterOffsetX = in.jitterPx;
    p.jitterOffsetY = in.jitterPy;
    p.exposureScale = 1.0f;
    {
        std::lock_guard<std::mutex> lk(gXessMtx);
        p.resetHistory = gXessNeedsReset ? 1 : 0;
    }
    p.inputWidth = in.renderW;
    p.inputHeight = in.renderH;

    xess_result_t r = gXessApi.execute(gXessContext, ctx->commandList, &p);

    // XeSS 会切换描述符堆 / 根签名 / PSO，恢复本模组的绘制堆。
    DeviceContext& dc = deviceContextForJni();
    if (dc.drawHeap) {
        ID3D12DescriptorHeap* heaps[] = { dc.drawHeap.Get() };
        ctx->commandList->SetDescriptorHeaps(1, heaps);
    }
    ctx->cachedPso = nullptr;
    ctx->currentPipeline = nullptr;

    if (r != XESS_RESULT_SUCCESS) {
        static bool logged = false;
        if (!logged) {
            logged = true;
            dbgLog("XeSS: Execute failed: %s", xessResultText(r).c_str());
        }
        std::lock_guard<std::mutex> lk(gXessMtx);
        gXessNeedsReset = true;
        err = std::string("XeSS: Execute failed ") + xessResultText(r);
        return false;
    }

    {
        std::lock_guard<std::mutex> lk(gXessMtx);
        gXessNeedsReset = false;
    }
    transitionTo(ctx, o.tex.Get(), D3D12_RESOURCE_STATE_UNORDERED_ACCESS,
        D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE);
    *outSrTex = o.tex.Get();

    static bool loggedOk = false;
    if (!loggedOk) {
        loggedOk = true;
        int quality = 0;
        {
            std::lock_guard<std::mutex> lk(gXessMtx);
            quality = gXessCfg.quality;
        }
        dbgLog("XeSS SR: ok render=%ux%u out=%ux%u quality=%d",
            in.renderW, in.renderH, s->width, s->height, quality);
    }
    return true;
}

std::string xessStatusText() {
    std::lock_guard<std::mutex> lk(gXessMtx);
    if (!gXessApi.module && gXessApi.loadFailed) {
        return "XeSS: 未找到 libxess.dll";
    }
    return gXessStatus;
}

void xessShutdown() {
    std::string waitErr;
    deviceWaitIdle(waitErr);
    {
        std::lock_guard<std::mutex> lk(gXessMtx);
        xessDestroyContextLocked();
        gXessContextCreateFailed = false;
        gXessStatus = "XeSS: 已关闭";
        gXessNeedsReset = true;
    }
    xessReleaseOutputs();
    ngxDlssSetExternalCapture(false);
}

}  // namespace dx12mc
