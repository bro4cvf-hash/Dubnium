// Reflex AntiLag low-latency frame pacing for DirectX 12.
// Supports native NVIDIA Reflex (dynamically loaded nvapi64.dll) plus a
// vendor-neutral D3D12 software Just-in-Time scheduler for any GPU.

#include "dx12_reflex_internal.h"

#include <algorithm>
#include <cstdio>

namespace dx12mc {

void reflexSetConfig(const ReflexConfig& cfg) {
    const int m = std::max(0, std::min(2, cfg.mode));
    const int b = (cfg.backend == 1) ? 1 : 0;
    const int off = std::max(-2000, std::min(2000, cfg.offsetUs));
    const int fps = (cfg.fpsLimit > 0 && cfg.fpsLimit < 260) ? cfg.fpsLimit : 0;

    const int prevMode = gReflex.mode.exchange(m, std::memory_order_acq_rel);
    const int prevBackend = gReflex.backend.exchange(b, std::memory_order_acq_rel);
    gReflex.offsetUs.store(off, std::memory_order_release);
    gReflex.fpsLimit.store(fps, std::memory_order_release);

    if (prevMode != m || prevBackend != b) {
        gReflex.latencyRevision.fetch_add(1, std::memory_order_release);
        // Reset phase-lock state on mode transitions to prevent burst/stall.
        gReflex.capTargetUs = 0.0;
        gReflex.lastCapSleepUs = 0.0;
        gReflex.lastCapLimit = 0;
    }

    std::lock_guard<std::mutex> lk(gReflex.apiMtx);
    if (gReflex.nvapiAvailable && !gReflex.nvapiFaulted && gReflex.device) {
        reflexApplyNvapiSleepModeLocked(/*force=*/false);
    }
}

ReflexConfig reflexGetConfig() {
    ReflexConfig out;
    out.mode = gReflex.mode.load(std::memory_order_relaxed);
    out.backend = gReflex.backend.load(std::memory_order_relaxed);
    out.offsetUs = gReflex.offsetUs.load(std::memory_order_relaxed);
    out.fpsLimit = gReflex.fpsLimit.load(std::memory_order_relaxed);
    return out;
}

bool reflexIsActive() {
    return gReflex.mode.load(std::memory_order_acquire) != 0;
}

bool reflexIsNvapiAvailable() {
    return reflexIsNvapiUsable();
}

bool reflexIsNvapiActive() {
    return gReflex.mode.load(std::memory_order_acquire) != 0
        && gReflex.backend.load(std::memory_order_acquire) == 0
        && reflexIsNvapiUsable();
}

bool reflexIsSoftwareActive() {
    return reflexIsActive() && !reflexIsNvapiActive();
}

uint32_t reflexLatencyRevision() {
    return gReflex.latencyRevision.load(std::memory_order_acquire);
}

unsigned int reflexDesiredMaxFrameLatency(unsigned int defaultMaxLatency) {
    if (reflexIsActive()) {
        return 1u;
    }
    return defaultMaxLatency;
}

void reflexWaitSurfaceLatencyHandle(void* waitableHandle) {
    if (!waitableHandle || !reflexIsSoftwareActive()) return;
    // Bounded wait keeps CPU in lockstep with swapchain flip queue (depth 1).
    WaitForSingleObjectEx(static_cast<HANDLE>(waitableHandle), 100, FALSE);
}

void reflexMark(ReflexMarkerType marker) {
    const uint64_t fid = gReflex.activeFrameId.load(std::memory_order_acquire);
    if (fid == 0) return;
    reflexMarkForFrame(marker, fid);
}

void reflexMarkForFrame(ReflexMarkerType marker, uint64_t frameId) {
    if (frameId == 0 || !reflexIsActive()) return;
    if (reflexIsNvapiActive()) {
        std::lock_guard<std::mutex> lk(gReflex.apiMtx);
        reflexEmitNvapiMarkerLocked(marker, frameId);
    }
}

uint64_t reflexOnCommandsReady() {
    const uint64_t fid = gReflex.activeFrameId.load(std::memory_order_acquire);
    if (fid == 0) return 0;

    gReflex.submittedFrameId.store(fid, std::memory_order_release);

    if (reflexIsNvapiActive()) {
        std::lock_guard<std::mutex> lk(gReflex.apiMtx);
        reflexEmitNvapiMarkerLocked(REFLEX_MARKER_RENDERSUBMIT_END, fid);
    } else if (gReflex.currentSimStartUs > 0.0) {
        const double nowUs = reflexQpcNowUs();
        const double preSubmitUs = nowUs - gReflex.currentSimStartUs;
        if (preSubmitUs > 50.0 && preSubmitUs < 200000.0) {
            reflexUpdateEma(gReflex.emaCpuPreSubmitUs, preSubmitUs, 0.25, 0.08);
        }
    }
    return fid;
}

uint64_t reflexSubmittedFrameId() {
    return gReflex.submittedFrameId.load(std::memory_order_acquire);
}

std::string reflexStatusText() {
    const int mode = gReflex.mode.load(std::memory_order_relaxed);
    const int backend = gReflex.backend.load(std::memory_order_relaxed);
    const bool nvReady = reflexIsNvapiUsable();

    char buf[160];
    if (mode == 0) {
        if (nvReady) {
            return "Reflex: Off (NVIDIA Reflex ready)";
        }
        return "Reflex: Off (Software scheduler ready)";
    }

    const bool boost = (mode == 2);
    if (backend == 0 && nvReady) {
        const float pcMs = gReflex.lastPcLatencyMs.load(std::memory_order_relaxed);
        const float gpuMs = gReflex.lastGpuTimeMs.load(std::memory_order_relaxed);
        if (pcMs > 0.0f) {
            snprintf(buf, sizeof(buf), "Reflex: NVIDIA Reflex%s · PC %.1fms · GPU %.1fms",
                boost ? " + Boost" : "", pcMs, gpuMs);
        } else {
            snprintf(buf, sizeof(buf), "Reflex: NVIDIA Reflex%s active",
                boost ? " + Boost" : "");
        }
        return buf;
    }

    const float errMs = gReflex.lastAlignErrMs.load(std::memory_order_relaxed);
    const float gpuMs = gReflex.lastGpuTimeMs.load(std::memory_order_relaxed);
    const int offUs = gReflex.offsetUs.load(std::memory_order_relaxed);
    snprintf(buf, sizeof(buf), "Reflex: Software%s · GPU %.1fms · Err %+.2fms · Off %+dus",
        boost ? " + Boost" : "", gpuMs, errMs, offUs);
    return buf;
}

}  // namespace dx12mc
