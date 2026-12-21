#include "dx12_device_internal.h"

namespace dx12mc::dev {

// Post-submit Present + DLSS-G/FG + profiling + deferred destroy maintenance.
void renderThreadFinishFrame(
    CommandContext* ctx, Dx12Surface* s, int bbIdx, int submitSlot, UINT64 value,
    bool sProf, double tProfWait0, double tProfWait1, double tProfSubmit1,
    double idleWaitMs, bool spscMode) {
    static constexpr size_t kProfWindow = 300;
    static UINT64 sProfFrames = 0;
    static double sProfWaitCmdMs = 0.0, sProfIdleWaitMs = 0.0, sProfSubmitMs = 0.0, sProfPresentMs = 0.0, sProfTotalMs = 0.0;
    static double sProfBeginWaitMs = 0.0;
    static float sProfWaitBuf[kProfWindow]{};
    static float sProfIdleWaitBuf[kProfWindow]{};
    static float sProfExecBuf[kProfWindow]{};
    static float sProfPresentBuf[kProfWindow]{};
    static float sProfTotalBuf[kProfWindow]{};
    static float sProfBeginWaitBuf[kProfWindow]{};

    // ---- DLSS-G：依次 Present 生成帧 + 保留的真实帧 ----
    std::vector<int> dlssPresented;
    bool dlssHandledPresent = false;
    if (s) {
        std::string dlssErr;
        if (ngxDlssPresentGeneratedFrames(s, ctx, dlssPresented, dlssErr)) {
            dlssHandledPresent = true;
        } else if (!dlssErr.empty()) {
            static std::string lastDlssPresentErr;
            if (dlssErr != lastDlssPresentErr) {
                lastDlssPresentErr = dlssErr;
                dbgLog("renderThread: DLSS-G present: %s", dlssErr.c_str());
            }
        }
    }

    // ---- 图形增强：帧生成（自研运动补偿插值，非 NVIDIA DLSS-G）----
    bool fgWillDraw = false;
    int fgFrames = 1;
    float fgWeight = 0.5f;
    NgxDlssFrameMotion fgMotion{};
    bool hasFgMotion = false;
    {
        int fgMode = 0;
        getFrameGenParams(fgMode, fgWeight, fgFrames);
        ++gFrameGen.realFrameCounter;
        if (fgMode == 1 && s && !dlssHandledPresent && !ngxDlssIsFgActive()
            && ngxDlssIsSoftwareFgActive()) {
            std::string fgErr;
            if (!fgEnsure(s, fgErr)) {
                static bool fgLogged = false;
                if (!fgLogged) { fgLogged = true; dbgLog("frameGen: ensure FAILED: %s", fgErr.c_str()); }
            } else {
                bool canInterp = false;
                if (fgCapture(s, canInterp, fgErr, bbIdx)) fgWillDraw = canInterp;
                else {
                    static bool fgLoggedCap = false;
                    if (!fgLoggedCap) { fgLoggedCap = true; dbgLog("frameGen: capture FAILED: %s", fgErr.c_str()); }
                }
                hasFgMotion = ngxDlssGetSoftwareFgMotion(submitSlot, fgMotion);
            }
        }
    }

    // ---- 图形增强：帧生成（先 present prev→cur 插值帧，最后 present 真实帧）----
    std::vector<int> fgPresented;
    bool fgHandledPresent = false;
    if (fgWillDraw && !dlssHandledPresent) {
        Dx12Surface* fgSurface = s ? s : getActiveSurface();
        const int count = std::max(1, std::min(5, fgFrames));
        bool anyPresented = false;
        bool genOk = true;
        beginFrameGenPacing(count + 1);
        (void)fgWeight;
        for (int i = 1; i <= count; ++i) {
            const float t = (float)i / (float)(count + 1);
            paceFrameGenPresent(i - 1);
            int fgIdx = -1;
            std::string fgErr;
            if (!fgDraw(fgSurface, t, hasFgMotion ? &fgMotion : nullptr,
                    submitSlot, fgIdx, fgErr)) {
                static bool fgLoggedDraw = false;
                if (!fgLoggedDraw) { fgLoggedDraw = true; dbgLog("frameGen: draw FAILED: %s", fgErr.c_str()); }
                genOk = false;
                break;
            }
            presentSurfaceInterpolated(fgSurface);
            if (fgIdx >= 0) fgPresented.push_back(fgIdx);
            anyPresented = true;
        }
        if (genOk) {
            paceFrameGenPresent(count);
            int realIdx = -1;
            std::string fgErr;
            if (fgDraw(fgSurface, 1.0f, nullptr, submitSlot, realIdx, fgErr)) {
                presentSurface(fgSurface, realIdx);
                if (realIdx >= 0) fgPresented.push_back(realIdx);
                fgHandledPresent = true;
            } else {
                static bool fgLoggedReal = false;
                if (!fgLoggedReal) { fgLoggedReal = true; dbgLog("frameGen: real draw FAILED: %s", fgErr.c_str()); }
                fgHandledPresent = anyPresented;
            }
        } else {
            fgHandledPresent = anyPresented;
        }
    }

    // present（presentSurface 返回 void）
    dbgLogDebug("renderThread: about to presentSurface qf=%llu bbIdx=%d dlss=%d fg=%d",
        (unsigned long long)gCtx.queueFenceValue, bbIdx,
        (int)dlssHandledPresent, (int)fgHandledPresent);
    if (!dlssHandledPresent && !fgHandledPresent) {
        const double tPresentStart = nowMs();
        presentSurface(s ? s : getActiveSurface(), bbIdx);
        const double presentElapsedMs = nowMs() - tPresentStart;
        if (presentElapsedMs > 50.0) {
            static std::atomic<ULONGLONG> sLastSlowPresentLogMs{0};
            const ULONGLONG now = GetTickCount64();
            ULONGLONG prev = sLastSlowPresentLogMs.load(std::memory_order_relaxed);
            if (now - prev >= 2000 && sLastSlowPresentLogMs.compare_exchange_strong(prev, now)) {
                const UINT64 qf = gCtx.queueFenceValue.load(std::memory_order_relaxed);
                const UINT64 done = gCtx.queueFence ? gCtx.queueFence->GetCompletedValue() : 0ULL;
                fprintf(stderr, "[dx12] [W11] slow Present: %.1fms (submitted=%llu presented=%llu qf=%llu completed=%llu)\n",
                    presentElapsedMs,
                    (unsigned long long)gSubmittedFrames,
                    (unsigned long long)gPresentedFrames,
                    (unsigned long long)qf,
                    (unsigned long long)done);
                fflush(stderr);
                dbgLog("[W11] slow Present: %.1fms (submitted=%llu presented=%llu qf=%llu completed=%llu)",
                    presentElapsedMs,
                    (unsigned long long)gSubmittedFrames,
                    (unsigned long long)gPresentedFrames,
                    (unsigned long long)qf,
                    (unsigned long long)done);
            }
        }
    }

    if (sProf) {
        const double tProfPresent1 = nowMs();
        const double wMs = tProfWait1 - tProfWait0;
        const double eMs = tProfSubmit1 - tProfWait1;
        const double pMs = tProfPresent1 - tProfSubmit1;
        const double totMs = tProfPresent1 - tProfWait0;
        const double bwMs = gLastBeginCmdWaitMs.exchange(0.0, std::memory_order_relaxed);
        const size_t slot = (size_t)(sProfFrames % kProfWindow);
        sProfWaitBuf[slot] = (float)wMs;
        sProfIdleWaitBuf[slot] = (float)idleWaitMs;
        sProfExecBuf[slot] = (float)eMs;
        sProfPresentBuf[slot] = (float)pMs;
        sProfTotalBuf[slot] = (float)totMs;
        sProfBeginWaitBuf[slot] = (float)bwMs;
        sProfWaitCmdMs += wMs;
        sProfIdleWaitMs += idleWaitMs;
        sProfSubmitMs += eMs;
        sProfPresentMs += pMs;
        sProfTotalMs += totMs;
        sProfBeginWaitMs += bwMs;
        if (++sProfFrames % kProfWindow == 0) {
            const double inv = 1.0 / (double)kProfWindow;
            auto calcStats = [](const float* src, float& p50, float& p95, float& p99, float& p999, float& mx) {
                float tmp[kProfWindow];
                std::memcpy(tmp, src, sizeof(tmp));
                std::sort(tmp, tmp + kProfWindow);
                p50  = tmp[kProfWindow / 2];
                p95  = tmp[(kProfWindow * 95) / 100];
                p99  = tmp[(kProfWindow * 99) / 100];
                p999 = tmp[(kProfWindow * 999) / 1000];
                mx   = tmp[kProfWindow - 1];
            };
            float wp50, wp95, wp99, wp999, wmax;
            float ip50, ip95, ip99, ip999, imax;
            float ep50, ep95, ep99, ep999, emax;
            float pp50, pp95, pp99, pp999, pmax;
            float tp50, tp95, tp99, tp999, tmax;
            float bp50, bp95, bp99, bp999, bmax;
            calcStats(sProfWaitBuf, wp50, wp95, wp99, wp999, wmax);
            calcStats(sProfIdleWaitBuf, ip50, ip95, ip99, ip999, imax);
            calcStats(sProfExecBuf, ep50, ep95, ep99, ep999, emax);
            calcStats(sProfPresentBuf, pp50, pp95, pp99, pp999, pmax);
            calcStats(sProfTotalBuf, tp50, tp95, tp99, tp999, tmax);
            calcStats(sProfBeginWaitBuf, bp50, bp95, bp99, bp999, bmax);
            const double low1Fps  = (tp99  > 0.0001f) ? (1000.0 / (double)tp99)  : 0.0;
            const double low01Fps = (tp999 > 0.0001f) ? (1000.0 / (double)tp999) : 0.0;
            dbgLog("P3-native prof n=%zu: "
                "waitCmd(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "idleWait(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "exec(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "present(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "beginCmdWait(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "total(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "1%%low=%.1ffps 0.1%%low=%.1ffps",
                kProfWindow,
                sProfWaitCmdMs * inv, wp50, wp95, wp99, wp999, wmax,
                sProfIdleWaitMs * inv, ip50, ip95, ip99, ip999, imax,
                sProfSubmitMs * inv, ep50, ep95, ep99, ep999, emax,
                sProfPresentMs * inv, pp50, pp95, pp99, pp999, pmax,
                sProfBeginWaitMs * inv, bp50, bp95, bp99, bp999, bmax,
                sProfTotalMs * inv, tp50, tp95, tp99, tp999, tmax,
                low1Fps, low01Fps);
            sProfWaitCmdMs = sProfIdleWaitMs = sProfSubmitMs = sProfPresentMs = sProfTotalMs = sProfBeginWaitMs = 0.0;
        }
    }

    if (dlssHandledPresent && s && s->swapChain) {
        s->cachedNextBackBufferIndex.store(
            static_cast<int>(s->swapChain->GetCurrentBackBufferIndex()), std::memory_order_release);
    }
    {
        std::lock_guard<std::mutex> lk(gPresentMtx);
        ++gPresentedFrames;
        gPresentedFramesAtomic.store(gPresentedFrames, std::memory_order_release);
    }
    gPresentCv.notify_all();

    if (!dlssPresented.empty()) {
        UINT64 pv = signalQueueFence();
        if (s) {
            for (int idx : dlssPresented) {
                if (idx >= 0 && idx < (int)kSurfaceBufferCount) {
                    s->surfacePresentFences[(size_t)idx].store(pv, std::memory_order_release);
                }
            }
        }
    } else if (s && !fgPresented.empty()) {
        UINT64 pv = signalQueueFence();
        if (bbIdx >= 0 && bbIdx < (int)kSurfaceBufferCount) {
            s->surfacePresentFences[(size_t)bbIdx].store(pv, std::memory_order_release);
        }
        for (int idx : fgPresented) {
            if (idx >= 0 && idx < (int)kSurfaceBufferCount) {
                s->surfacePresentFences[(size_t)idx].store(pv, std::memory_order_release);
            }
        }
    } else if (s && bbIdx >= 0 && bbIdx < (int)kSurfaceBufferCount) {
        s->surfacePresentFences[(size_t)bbIdx].store(value, std::memory_order_release);
    }

    dbgLogDebug("renderThread: post-present qf=%llu openList=%d",
        (unsigned long long)gCtx.queueFenceValue.load(std::memory_order_relaxed),
        gOpenListCount.load(std::memory_order_relaxed));
    // In SPSC mode, skip background deletes when frames are queued in the ring so
    // pending frees never delay a ready frame; allow periodic flush every 60 frames
    // only when not backlogged (<=1 queued entry).
    const bool allowFlushDeletes = !spscMode || [&]() {
        const uint64_t t = gSpscRing.tail.load(std::memory_order_relaxed);
        const uint64_t h = gSpscRing.head.load(std::memory_order_acquire);
        const uint64_t queued = (h >= t) ? (h - t) : 0;
        return queued == 0 || (queued <= 1 && gPresentedFrames > 0 && (gPresentedFrames % 60) == 0);
    }();
    if (allowFlushDeletes) {
        flushPendingDeletes(/*force=*/false, /*timeBudgeted=*/true);
    }
    if (gPresentedFrames > 0 && (gPresentedFrames % 60) == 0) {
        gPsoFlushPending.store(true, std::memory_order_relaxed);
        if ((gPresentedFrames % 120) == 0) {
            gMaintTickFrame.store(gPresentedFrames, std::memory_order_relaxed);
            if (sProf && (gPresentedFrames % 600) == 0) {
                gDestroyProfPending.store(true, std::memory_order_relaxed);
            }
            gMaintTickPending.store(true, std::memory_order_release);
        }
        gDestroyCv.notify_one();
    }
}

}  // namespace dx12mc::dev
