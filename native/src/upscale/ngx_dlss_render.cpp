// DLSS 超分（Super Resolution）与 DLSS 帧生成（DLSS-G）公开 API 入口。
//
// 资源与数据流：
//   1. 世界渲染完成（深度尚未被手部/GUI 清除）时，Java 侧调用
//      ngxDlssCaptureFrame：用 compute shader 读取世界深度，写出保留深度
//      (R32_FLOAT) 与相机运动矢量 (R16G16_FLOAT)。
//   2. 最终 blit 之前，ngxDlssEvaluateSr 以低分辨率主颜色 + 深度 + MV 求值
//      DLSS 超分，输出全分辨率纹理；blit 改用它作为源。
//   3. blit 绘制完成后，ngxDlssAfterBlit 把真实 backbuffer 复制到保留纹理，
//      作为 DLSS-G 的 pBackbuffer 求值 1..3 张生成帧，并把待呈现条目入队。
//   4. 渲染线程在 submit 之后调用 ngxDlssPresentGeneratedFrames：依次把生成帧
//      和保留的真实帧复制到 swapchain backbuffer 并 present。
//
// 运动矢量只包含相机运动（没有逐物体 MV），这是当前模组的已知精度限制。

#include "ngx_dlss_render_internal.h"
#include "xess_render.h"

#include <algorithm>

namespace dx12mc {

// ---------------------------------------------------------------------------
// 公开 API
// ---------------------------------------------------------------------------

void ngxDlssSetConfig(const NgxDlssConfig& cfg) {
    NgxDlssConfig next = cfg;
    next.quality = std::max(0, std::min(5, next.quality));
    next.preset = std::max(0, std::min(13, next.preset));
    next.fgFrames = std::max(1, std::min(kMaxDlssFrames, next.fgFrames));

    const bool changed = next.srEnabled != gDlssCfg.srEnabled
        || next.quality != gDlssCfg.quality || next.preset != gDlssCfg.preset
        || next.fgEnabled != gDlssCfg.fgEnabled || next.fgFrames != gDlssCfg.fgFrames;
    // SR/FG 开关会改变槽位纹理的分配（XeSS-only 时不分配 DLSS 输出纹理）。
    const bool dlssTexturesChanged = next.srEnabled != gDlssCfg.srEnabled
        || next.fgEnabled != gDlssCfg.fgEnabled;
    gDlssCfg = next;
    if (changed) {
        if (dlssTexturesChanged) gDlssResourcesDirty = true;
        // 档位/开关变化后允许重新尝试创建 SR feature。
        gDlssSrProbeFailed = false;
        gDlssSrNeedsReset = true;
        gDlssFgNeedsReset = true;
        gDlssMvReset = true;
        if (!gDlssCfg.fgEnabled) {
            gDlssFgFeatureActive.store(false);
            // 关闭帧生成时丢弃尚未消费的呈现条目，避免渲染线程继续 present
            // 已经不该显示的生成帧。
            std::lock_guard<std::mutex> lk(gDlssPendingMtx);
            gDlssPending.clear();
            gDlssPendingNonEmpty.store(false, std::memory_order_release);
        }
        dbgLog("DLSS config: sr=%d quality=%d preset=%d fg=%d frames=%d",
            (int)gDlssCfg.srEnabled, gDlssCfg.quality, gDlssCfg.preset,
            (int)gDlssCfg.fgEnabled, gDlssCfg.fgFrames);
    }
}

bool ngxDlssIsSrAvailable() {
    NgxState st = ngxGetState();
    // dlssAvailable 是初始化时的能力位（ProjectID + CUSTOM 下会误报 false），
    // 因此只要求 NGX 已初始化且 CreateFeature 没有实测失败过。
    // 实测失败后即使 dlssAvailable=true 也不再重试，避免每帧 deviceWaitIdle 卡顿。
    return st.initialized && !gDlssSrProbeFailed;
}

bool ngxDlssIsFgAvailable() {
    NgxState st = ngxGetState();
    return st.initialized && st.frameGenAvailable;
}

bool ngxDlssIsSrActive() {
    return gDlssCfg.srEnabled && gDlssSrFeature != nullptr && gDlssFrameActive;
}

bool ngxDlssIsFgActive() {
    return gDlssCfg.fgEnabled && gDlssFgFeatureActive.load();
}

void ngxDlssBeginFrame(bool active, bool notRenderingGameFrames) {
    ++gDlssFrameCounter;
    gDlssFrameActive = active;
    gDlssNotRenderingGameFrames = notRenderingGameFrames;
    if (!active) {
        gDlssSrNeedsReset = true;
        gDlssFgNeedsReset = true;
        gDlssMvReset = true;
    }
    if (notRenderingGameFrames) {
        gDlssFgNeedsReset = true;
    }
    gDlssCapture.valid = false;
    gDlssCaptureSlot = -1;
    gDlssCaptureFrameId = 0;
}

bool ngxDlssCaptureFrame(CommandContext* ctx, Dx12Surface* s, Dx12Object* depthTex,
    const float* data, int count, std::string& err) {
    return dlssCaptureFrameImpl(ctx, s, depthTex, data, count, err);
}

void ngxDlssBindSoftwareFgMotion(CommandContext* ctx) {
    if (!ctx) return;
    int slot = (int)ctx->currentListSlot;
    if (slot < 0 || slot >= (int)kCommandRingSize) return;
    NgxDlssFrameMotion m{};
    if (gDlssCapture.valid && gDlssCapture.slot == slot && gDlssCapture.frameId == gDlssFrameCounter) {
        DlssSlotResources& sr = gDlssSlots[slot];
        if (sr.valid()) {
            m.mv = sr.mv.Get();
            m.depth = sr.depth.Get();
            m.renderW = gDlssCapture.renderW;
            m.renderH = gDlssCapture.renderH;
            m.outW = gDlssCapture.outW;
            m.outH = gDlssCapture.outH;
            m.valid = m.mv != nullptr;
        }
    }
    gDlssFgMotionBindings[slot] = m;
}

bool ngxDlssGetSoftwareFgMotion(int slot, NgxDlssFrameMotion& out) {
    out = NgxDlssFrameMotion{};
    if (slot < 0 || slot >= (int)kCommandRingSize) return false;
    out = gDlssFgMotionBindings[slot];
    return out.valid && out.mv != nullptr && out.renderW > 0 && out.renderH > 0;
}

void ngxDlssSetSoftwareFgActive(bool active) {
    gDlssSoftwareFgActive.store(active, std::memory_order_relaxed);
}

bool ngxDlssIsSoftwareFgActive() {
    return gDlssSoftwareFgActive.load(std::memory_order_relaxed);
}

void ngxDlssReset() {
    gDlssSrNeedsReset = true;
    gDlssFgNeedsReset = true;
    gDlssMvReset = true;
    gDlssHasPrev = false;
    gDlssCapture.valid = false;
    for (auto& b : gDlssFgMotionBindings) b = NgxDlssFrameMotion{};
}

void ngxDlssSetExternalCapture(bool enabled) {
    const bool prev = gDlssExternalCapture.exchange(enabled);
    if (prev == enabled) return;
    // 外部后端开关会改变槽位纹理分配（XeSS-only 不需要 DLSS 输出纹理）。
    gDlssResourcesDirty = true;
    gDlssMvReset = true;
    gDlssCapture.valid = false;
    dbgLog("DLSS capture: external backend %s", enabled ? "on" : "off");
}

bool ngxDlssGetCapturedInputs(CommandContext* ctx, NgxDlssCapturedInputs& out) {
    out = NgxDlssCapturedInputs{};
    if (!ctx || !gDlssCapture.valid) return false;
    if (gDlssCapture.slot != (int)ctx->currentListSlot) return false;
    if (gDlssCapture.frameId != gDlssFrameCounter) return false;
    DlssSlotResources& sr = gDlssSlots[gDlssCapture.slot];
    if (!sr.depth || !sr.mv) return false;
    out.depth = sr.depth.Get();
    out.mv = sr.mv.Get();
    out.renderW = gDlssCapture.renderW;
    out.renderH = gDlssCapture.renderH;
    out.outW = gDlssCapture.outW;
    out.outH = gDlssCapture.outH;
    out.jitterPx = gDlssCapture.jitterPx;
    out.jitterPy = gDlssCapture.jitterPy;
    return true;
}

bool ngxDlssEnsureCaptureResources(CommandContext* ctx, std::string& err) {
    return dlssEnsureResources(ctx, nullptr, err);
}

bool ngxDlssEvaluateSr(CommandContext* ctx, Dx12Surface* s, Dx12Object* colorTex,
    ID3D12Resource** outSrTex, std::string& err) {
    return dlssEvaluateSrImpl(ctx, s, colorTex, outSrTex, err);
}

void ngxDlssAfterBlit(CommandContext* ctx, Dx12Surface* s, std::string& err) {
    std::string localErr;
    if (!dlssAfterBlitImpl(ctx, s, nullptr, localErr) && !localErr.empty()) {
        static std::string lastErr;
        if (localErr != lastErr) {
            lastErr = localErr;
            dbgLog("DLSS-G: %s", localErr.c_str());
        }
        err = localErr;
    }
}

bool ngxDlssPresentGeneratedFrames(Dx12Surface* s, CommandContext* mainCtx,
    std::vector<int>& presentedIndices, std::string& err) {
    return dlssPresentGeneratedFramesImpl(s, mainCtx, presentedIndices, err);
}

void ngxRenderShutdown() {
    // XeSS 与 DLSS 共用捕获资源；先释放 XeSS context 再拆捕获管线。
    xessShutdown();
    waitForPendingPresents();
    std::string err;
    deviceWaitIdle(err);
    {
        std::lock_guard<std::mutex> lk(gDlssPendingMtx);
        gDlssPending.clear();
        gDlssPendingNonEmpty.store(false, std::memory_order_release);
    }
    dlssReleaseFeatures();
    dlssReleaseSlotResources();
    if (gDlssPresentCtx) {
        destroyCommandEncoder(gDlssPresentCtx);
        gDlssPresentCtx = nullptr;
    }
    gDlssCompute.pso.Reset();
    gDlssCompute.rootSig.Reset();
    gDlssCompute.heap.Reset();
    gDlssCompute.ready = false;
    gDlssResourcesDirty = true;
    gDlssHasPrev = false;
    gDlssCapture = DlssFrameCapture{};
    for (auto& b : gDlssFgMotionBindings) b = NgxDlssFrameMotion{};
    gDlssFrameActive = false;
    gDlssNotRenderingGameFrames = false;
}

}  // namespace dx12mc
