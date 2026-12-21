// Vendor-neutral D3D12 software Just-in-Time scheduler and high-precision sleep.

#include "dx12_reflex_internal.h"

#include <algorithm>
#include <cmath>

namespace dx12mc {

static HANDLE getWaitableTimer() {
    static thread_local HANDLE sTimer = []() -> HANDLE {
#ifndef CREATE_WAITABLE_TIMER_HIGH_RESOLUTION
#define CREATE_WAITABLE_TIMER_HIGH_RESOLUTION 0x00000002
#endif
        HANDLE h = CreateWaitableTimerExW(
            nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
        if (!h) {
            h = CreateWaitableTimerW(nullptr, FALSE, nullptr);
        }
        return h;
    }();
    return sTimer;
}

// High-precision sleep for target duration (microseconds), clamped to 100 ms.
void reflexSleepPreciseUs(double sleepUs) {
    if (sleepUs <= 5.0) return;
    if (sleepUs > 100000.0) sleepUs = 100000.0;

    const double startUs = reflexQpcNowUs();
    const double targetUs = startUs + sleepUs;
    constexpr double kSpinCushionUs = 3000.0;

    double remainingUs = sleepUs;
    if (remainingUs > kSpinCushionUs + 500.0) {
        HANDLE timer = getWaitableTimer();
        if (timer) {
            LARGE_INTEGER due{};
            const int64_t wait100ns = static_cast<int64_t>((remainingUs - kSpinCushionUs) * 10.0);
            if (wait100ns > 0) {
                due.QuadPart = -wait100ns;
                if (SetWaitableTimer(timer, &due, 0, nullptr, nullptr, FALSE)) {
                    WaitForSingleObject(timer, 120);
                }
            }
        }
    }

    while (true) {
        const double nowUs = reflexQpcNowUs();
        if (nowUs >= targetUs) break;
        reflexCpuPause();
    }
}

// Non-blocking drain of completed frames using the device queue fence.
void reflexPollCompletedGpuFrames(double nowUs) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence) return;
    const uint64_t completed = dc.queueFence->GetCompletedValue();
    if (completed == UINT64_MAX) return; // Device removed

    std::lock_guard<std::mutex> lk(gReflex.ringMtx);
    for (auto& entry : gReflex.ring) {
        if (!entry.completed && entry.fenceValue > 0 && completed >= entry.fenceValue) {
            entry.completed = true;
            if (entry.fenceValue > gReflex.lastCompletedFenceValue) {
                if (gReflex.hasGpuSample && gReflex.lastCompletedGpuTimeUs > 0.0) {
                    const double dtGpuUs = nowUs - gReflex.lastCompletedGpuTimeUs;
                    // Skip updating emaGpuFrameUs from sleep-inflated wall intervals while an FPS cap
                    // is actively sleeping; otherwise emaGpuFrameUs drifts up to the cap interval
                    // (e.g. 8,333 us at 120 FPS) even when true GPU time is < 0.5 ms.
                    if (gReflex.lastCapSleepUs <= 50.0 && dtGpuUs > 100.0 && dtGpuUs < 200000.0) {
                        reflexUpdateEma(gReflex.emaGpuFrameUs, dtGpuUs, 0.25, 0.08);
                        gReflex.lastGpuTimeMs.store(static_cast<float>(gReflex.emaGpuFrameUs * 0.001),
                            std::memory_order_relaxed);
                    }
                }
                // Alignment error: how long before/after GPU completion we submitted this frame.
                const double errUs = entry.submitTimeUs - gReflex.lastCompletedGpuTimeUs;
                if (gReflex.hasGpuSample && gReflex.lastCapSleepUs <= 50.0 && std::fabs(errUs) < 100000.0) {
                    reflexUpdateEma(gReflex.emaAlignErrUs, errUs, 0.15, 0.10);
                    gReflex.lastAlignErrMs.store(static_cast<float>(gReflex.emaAlignErrUs * 0.001),
                        std::memory_order_relaxed);
                }
                gReflex.lastCompletedGpuTimeUs = nowUs;
                gReflex.lastCompletedFenceValue = entry.fenceValue;
                gReflex.hasGpuSample = true;
            }
        }
    }
}

uint64_t reflexNewestInFlightFence(double& outSubmitTimeUs) {
    std::lock_guard<std::mutex> lk(gReflex.ringMtx);
    uint64_t newest = 0;
    double submitUs = 0.0;
    for (const auto& entry : gReflex.ring) {
        if (!entry.completed && entry.fenceValue > newest) {
            newest = entry.fenceValue;
            submitUs = entry.submitTimeUs;
        }
    }
    outSubmitTimeUs = submitUs;
    return newest;
}

void reflexBeginFrame(int fpsLimit) {
    const int mode = gReflex.mode.load(std::memory_order_acquire);
    if (mode == 0) {
        gReflex.activeFrameId.store(0, std::memory_order_release);
        return;
    }

    const int normalizedFps = (fpsLimit > 0 && fpsLimit < 260) ? fpsLimit : 0;
    if (gReflex.fpsLimit.load(std::memory_order_relaxed) != normalizedFps) {
        gReflex.fpsLimit.store(normalizedFps, std::memory_order_release);
    }

    if (reflexIsNvapiActive()) {
        std::lock_guard<std::mutex> lk(gReflex.apiMtx);
        reflexApplyNvapiSleepModeLocked(/*force=*/false);
        if (reflexShouldUseNvapiLocked() && gReflex.pSleep) {
            NvAPI_Status st = gReflex.pSleep(gReflex.device);
            if (st != kNvApiOk) {
                dbgLog("reflex: NvAPI_D3D_Sleep failed status=%d; switching to software scheduler", (int)st);
                gReflex.nvapiFaulted = true;
                gReflex.nvapiFaultedAtomic.store(true, std::memory_order_release);
                gReflex.latencyRevision.fetch_add(1, std::memory_order_release);
            } else {
                const uint64_t fid = gReflex.frameCounter.fetch_add(1, std::memory_order_relaxed) + 1;
                gReflex.activeFrameId.store(fid, std::memory_order_release);
                reflexEmitNvapiMarkerLocked(REFLEX_MARKER_SIMULATION_START, fid);
                reflexPollNvapiLatencyLocked();
                return;
            }
        }
    }

    // ---- Vendor-neutral Low-Latency Software Scheduler ----
    const double now0Us = reflexQpcNowUs();
    reflexPollCompletedGpuFrames(now0Us);

    // 1. Just-in-time GPU queue alignment sleep.
    double submitUs = 0.0;
    const uint64_t inFlightFence = reflexNewestInFlightFence(submitUs);
    double jitSleepUs = 0.0;
    if (inFlightFence > 0 && gReflex.hasGpuSample && submitUs > 0.0) {
        // Predict when the GPU will finish the work already queued.
        const double predictedGpuDoneUs = std::max(submitUs, gReflex.lastCompletedGpuTimeUs)
            + gReflex.emaGpuFrameUs;
        // Boost mode trims the safety margin slightly to minimize queue residence.
        const double baseMarginUs = (mode == 2) ? 250.0 : 500.0;
        const double targetWakeUs = predictedGpuDoneUs
            - gReflex.emaCpuPreSubmitUs
            - baseMarginUs
            + static_cast<double>(gReflex.offsetUs.load(std::memory_order_relaxed));
        jitSleepUs = targetWakeUs - now0Us;
    }

    // 2. Frame-start FPS cap (replaces end-of-frame limiter so input is freshest).
    double capSleepUs = 0.0;
    if (normalizedFps > 0) {
        const double frameIntervalUs = 1000000.0 / static_cast<double>(normalizedFps);
        if (gReflex.lastCapLimit != normalizedFps || gReflex.capTargetUs <= 0.0) {
            gReflex.lastCapLimit = normalizedFps;
            gReflex.capTargetUs = now0Us;
        }
        const double nextTargetUs = gReflex.capTargetUs + frameIntervalUs;
        capSleepUs = nextTargetUs - now0Us;
        if (capSleepUs <= 0.0) {
            gReflex.capTargetUs = (now0Us - nextTargetUs <= frameIntervalUs) ? nextTargetUs : now0Us;
        }
    } else {
        gReflex.lastCapLimit = 0;
        gReflex.capTargetUs = 0.0;
        gReflex.lastCapSleepUs = 0.0;
    }

    // When an FPS cap has positive headroom, let capSleepUs own frame-start spacing directly
    // instead of allowing stale emaGpuFrameUs/lastCompletedGpuTimeUs to over-sleep right after
    // a single frame hitch. On the first late frame (prevCapSleepUs > 50), recover immediately
    // with 0 sleep; on sustained GPU-bound frames, re-engage JIT alignment cleanly.
    const bool prevCappedHeadroom = (normalizedFps > 0 && gReflex.lastCapSleepUs > 50.0);
    const bool cappedPositive = (normalizedFps > 0 && capSleepUs > 0.0);
    const double desiredSleepUs = cappedPositive
        ? capSleepUs
        : (prevCappedHeadroom ? 0.0 : jitSleepUs);
    gReflex.lastCapSleepUs = cappedPositive ? capSleepUs : 0.0;
    if (desiredSleepUs > 10.0) {
        const double elapsedUs = reflexQpcNowUs() - now0Us;
        if (desiredSleepUs > elapsedUs + 5.0) {
            reflexSleepPreciseUs(desiredSleepUs - elapsedUs);
        }
    }

    const double wakeUs = reflexQpcNowUs();
    if (normalizedFps > 0 && capSleepUs > 0.0) {
        const double frameIntervalUs = 1000000.0 / static_cast<double>(normalizedFps);
        const double targetUs = gReflex.capTargetUs + frameIntervalUs;
        gReflex.capTargetUs = (wakeUs - targetUs <= frameIntervalUs) ? targetUs : wakeUs;
    }

    gReflex.lastFrameStartUs = wakeUs;
    gReflex.currentSimStartUs = wakeUs;

    const uint64_t fid = gReflex.frameCounter.fetch_add(1, std::memory_order_relaxed) + 1;
    gReflex.activeFrameId.store(fid, std::memory_order_release);
}

void reflexRecordSubmitFence(uint64_t frameId, uint64_t fenceValue) {
    if (fenceValue == 0) return;
    const double nowUs = reflexQpcNowUs();
    std::lock_guard<std::mutex> lk(gReflex.ringMtx);
    InFlightFrame& slot = gReflex.ring[gReflex.ringHead];
    slot.frameId = frameId;
    slot.fenceValue = fenceValue;
    slot.submitTimeUs = nowUs;
    slot.completed = false;
    gReflex.ringHead = (gReflex.ringHead + 1) % ReflexState::kRingSize;
}

}  // namespace dx12mc
