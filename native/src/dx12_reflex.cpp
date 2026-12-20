// Reflex AntiLag low-latency frame pacing for DirectX 12.
// Supports native NVIDIA Reflex (dynamically loaded nvapi64.dll) plus a
// vendor-neutral D3D12 software Just-in-Time scheduler for any GPU.

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include "dx12_reflex.h"
#include "dx12_device.h"

#include <windows.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <mutex>
#if defined(_M_X64) || defined(_M_IX86)
#include <immintrin.h>
#endif

namespace dx12mc {

namespace {

// ---------------------------------------------------------------------------
// NVAPI dynamic definitions (matching NVIDIA/nvapi/main/nvapi.h & nvapi_interface.h)
// ---------------------------------------------------------------------------
using NvU8 = uint8_t;
using NvU32 = uint32_t;
using NvU64 = uint64_t;
using NvBool = uint8_t;
using NvAPI_Status = int32_t;

constexpr NvAPI_Status kNvApiOk = 0;
constexpr NvU32 kNvIdInitialize          = 0x0150e828u;
constexpr NvU32 kNvIdUnload              = 0xd22bdd7eu;
constexpr NvU32 kNvIdD3DSetSleepMode     = 0xac1ca9e0u;
constexpr NvU32 kNvIdD3DSleep            = 0x852cd1d2u;
constexpr NvU32 kNvIdD3DSetLatencyMarker = 0xd9984c05u;
constexpr NvU32 kNvIdD3DGetLatency       = 0x1a587f9cu;

#define DX12_MAKE_NVAPI_VER(typeName, ver) (NvU32)(sizeof(typeName) | ((ver) << 16))

#pragma pack(push, 8)
struct NvSetSleepModeParamsV1 {
    NvU32  version;
    NvBool bLowLatencyMode;
    NvBool bLowLatencyBoost;
    NvU32  minimumIntervalUs;
    NvBool bUseMarkersToOptimize;
    NvBool bUseMinQueueTime;
    NvU8   rsvd[30];
};
static_assert(sizeof(NvSetSleepModeParamsV1) == 44, "NV_SET_SLEEP_MODE_PARAMS_V1 size");

struct NvLatencyMarkerParamsV1 {
    NvU32  version;
    NvU64  frameID;
    NvU32  markerType;
    NvU64  rsvd0;
    NvU8   rsvd[56];
};
static_assert(sizeof(NvLatencyMarkerParamsV1) == 88, "NV_LATENCY_MARKER_PARAMS_V1 size");

struct NvLatencyFrameReportV1 {
    NvU64 frameID;
    NvU64 inputSampleTime;
    NvU64 simStartTime;
    NvU64 simEndTime;
    NvU64 renderSubmitStartTime;
    NvU64 renderSubmitEndTime;
    NvU64 presentStartTime;
    NvU64 presentEndTime;
    NvU64 driverStartTime;
    NvU64 driverEndTime;
    NvU64 osRenderQueueStartTime;
    NvU64 osRenderQueueEndTime;
    NvU64 gpuRenderStartTime;
    NvU64 gpuRenderEndTime;
    NvU32 gpuActiveRenderTimeUs;
    NvU32 gpuFrameTimeUs;
    NvU64 cameraConstructedTime;
    NvU32 crossAdapterCopyTimeUs;
    NvU32 aiFrameTimeUs;
    NvU8  rsvd[104];
};
static_assert(sizeof(NvLatencyFrameReportV1) == 240, "FrameReport size");

struct NvLatencyResultParamsV1 {
    NvU32 version;
    NvLatencyFrameReportV1 frameReport[64];
    NvU8  rsvd[32];
};
static_assert(sizeof(NvLatencyResultParamsV1) == 15400, "NV_LATENCY_RESULT_PARAMS_V1 size");
#pragma pack(pop)

using PfnNvQueryInterface   = void*(__cdecl*)(NvU32);
using PfnNvInitialize       = NvAPI_Status(__cdecl*)();
using PfnNvUnload           = NvAPI_Status(__cdecl*)();
using PfnNvD3DSetSleepMode  = NvAPI_Status(__cdecl*)(IUnknown*, NvSetSleepModeParamsV1*);
using PfnNvD3DSleep         = NvAPI_Status(__cdecl*)(IUnknown*);
using PfnNvD3DSetMarker     = NvAPI_Status(__cdecl*)(IUnknown*, NvLatencyMarkerParamsV1*);
using PfnNvD3DGetLatency    = NvAPI_Status(__cdecl*)(IUnknown*, NvLatencyResultParamsV1*);

// ---------------------------------------------------------------------------
// QPC + high-resolution waitable timer helpers
// ---------------------------------------------------------------------------
inline int64_t qpcFreq() {
    static const int64_t f = []() {
        LARGE_INTEGER li{};
        QueryPerformanceFrequency(&li);
        return li.QuadPart > 0 ? li.QuadPart : 10000000LL;
    }();
    return f;
}

inline double qpcNowUs() {
    LARGE_INTEGER li{};
    QueryPerformanceCounter(&li);
    return (static_cast<double>(li.QuadPart) * 1000000.0) / static_cast<double>(qpcFreq());
}

inline void cpuPause() {
#if defined(_M_X64) || defined(_M_IX86)
    _mm_pause();
#else
    SwitchToThread();
#endif
}

HANDLE getWaitableTimer() {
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
void sleepPreciseUs(double sleepUs) {
    if (sleepUs <= 5.0) return;
    if (sleepUs > 100000.0) sleepUs = 100000.0;

    const double startUs = qpcNowUs();
    const double targetUs = startUs + sleepUs;
    constexpr double kSpinCushionUs = 1500.0;

    double remainingUs = sleepUs;
    if (remainingUs > kSpinCushionUs + 250.0) {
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
        const double nowUs = qpcNowUs();
        if (nowUs >= targetUs) break;
        cpuPause();
    }
}

// ---------------------------------------------------------------------------
// Global state
// ---------------------------------------------------------------------------
struct InFlightFrame {
    uint64_t frameId = 0;
    uint64_t fenceValue = 0;
    double submitTimeUs = 0.0;
    bool completed = true;
};

struct ReflexState {
    std::mutex apiMtx; // Protects NVAPI calls, config sync, and telemetry updates

    ID3D12Device* device = nullptr;
    HMODULE nvapiModule = nullptr;
    PfnNvInitialize pInit = nullptr;
    PfnNvUnload pUnload = nullptr;
    PfnNvD3DSetSleepMode pSetSleepMode = nullptr;
    PfnNvD3DSleep pSleep = nullptr;
    PfnNvD3DSetMarker pSetMarker = nullptr;
    PfnNvD3DGetLatency pGetLatency = nullptr;
    bool nvapiInitialized = false;
    bool nvapiAvailable = false;
    bool nvapiFaulted = false;
    bool nvapiSleepModeApplied = false;
    int appliedMode = -1;
    int appliedBackend = -1;
    uint32_t appliedMinIntervalUs = 0;
    bool appliedBoost = false;

    std::atomic<int> mode{0};       // 0=Off, 1=On, 2=On+Boost
    std::atomic<int> backend{0};    // 0=Auto, 1=Force Software
    std::atomic<int> offsetUs{0};   // -2000..+2000 us
    std::atomic<int> fpsLimit{0};
    std::atomic<bool> nvapiReadyAtomic{false};
    std::atomic<bool> nvapiFaultedAtomic{false};
    std::atomic<uint32_t> latencyRevision{1};

    std::atomic<uint64_t> frameCounter{0};
    std::atomic<uint64_t> activeFrameId{0};
    std::atomic<uint64_t> submittedFrameId{0};

    // Software scheduler state (accessed primarily on main thread; fence ring locked lightly)
    double lastFrameStartUs = 0.0;
    double capTargetUs = 0.0;
    int lastCapLimit = 0;
    double currentSimStartUs = 0.0;
    double lastCompletedGpuTimeUs = 0.0;
    uint64_t lastCompletedFenceValue = 0;

    // Outlier-resistant EMA estimators (microseconds)
    double emaCpuPreSubmitUs = 2500.0;
    double emaGpuFrameUs = 4000.0;
    double emaAlignErrUs = 0.0;
    bool hasGpuSample = false;

    // Ring buffer of submitted frames for non-blocking GPU fence completion tracking
    std::mutex ringMtx;
    static constexpr size_t kRingSize = 16;
    std::array<InFlightFrame, kRingSize> ring{};
    size_t ringHead = 0;

    // Telemetry snapshot (read by UI status line)
    std::atomic<float> lastPcLatencyMs{0.0f};
    std::atomic<float> lastGpuTimeMs{0.0f};
    std::atomic<float> lastAlignErrMs{0.0f};
    uint64_t telemetryFrameTick = 0;
    NvLatencyResultParamsV1 latencyBuf{};
};

ReflexState gReflex;

inline bool isNvapiUsable() {
    return gReflex.nvapiReadyAtomic.load(std::memory_order_acquire)
        && !gReflex.nvapiFaultedAtomic.load(std::memory_order_acquire);
}

inline uint32_t fpsLimitToIntervalUs(int fpsLimit) {
    if (fpsLimit <= 0 || fpsLimit >= 260) return 0u;
    return static_cast<uint32_t>(1000000.0 / static_cast<double>(fpsLimit));
}

bool shouldUseNvapiLocked() {
    const int m = gReflex.mode.load(std::memory_order_relaxed);
    const int b = gReflex.backend.load(std::memory_order_relaxed);
    return m != 0 && b == 0 && gReflex.nvapiAvailable && !gReflex.nvapiFaulted && gReflex.device != nullptr;
}

void applyNvapiSleepModeLocked(bool force = false) {
    if (!gReflex.nvapiAvailable || gReflex.nvapiFaulted || !gReflex.device || !gReflex.pSetSleepMode) {
        return;
    }
    const int m = gReflex.mode.load(std::memory_order_relaxed);
    const int b = gReflex.backend.load(std::memory_order_relaxed);
    const bool enable = (m != 0 && b == 0);
    const bool boost = (enable && m == 2);
    const uint32_t minIntervalUs = enable ? fpsLimitToIntervalUs(gReflex.fpsLimit.load(std::memory_order_relaxed)) : 0u;

    if (!force && gReflex.nvapiSleepModeApplied
        && gReflex.appliedMode == m
        && gReflex.appliedBackend == b
        && gReflex.appliedBoost == boost
        && gReflex.appliedMinIntervalUs == minIntervalUs) {
        return;
    }

    NvSetSleepModeParamsV1 params{};
    params.version = DX12_MAKE_NVAPI_VER(NvSetSleepModeParamsV1, 1);
    params.bLowLatencyMode = enable ? 1u : 0u;
    params.bLowLatencyBoost = boost ? 1u : 0u;
    params.minimumIntervalUs = minIntervalUs;
    params.bUseMarkersToOptimize = enable ? 1u : 0u;
    params.bUseMinQueueTime = 0u;

    NvAPI_Status st = gReflex.pSetSleepMode(gReflex.device, &params);
    if (st == kNvApiOk) {
        gReflex.nvapiSleepModeApplied = true;
        gReflex.appliedMode = m;
        gReflex.appliedBackend = b;
        gReflex.appliedBoost = boost;
        gReflex.appliedMinIntervalUs = minIntervalUs;
        dbgLogInfo("reflex: NvAPI_D3D_SetSleepMode ok (enable=%d boost=%d minIntervalUs=%u)",
            enable ? 1 : 0, boost ? 1 : 0, minIntervalUs);
    } else {
        dbgLog("reflex: NvAPI_D3D_SetSleepMode FAILED status=%d; falling back to software scheduler",
            (int)st);
        gReflex.nvapiFaulted = true;
        gReflex.nvapiFaultedAtomic.store(true, std::memory_order_release);
        gReflex.latencyRevision.fetch_add(1, std::memory_order_release);
    }
}

void emitNvapiMarkerLocked(ReflexMarkerType marker, uint64_t frameId) {
    if (!shouldUseNvapiLocked() || !gReflex.pSetMarker || frameId == 0) return;
    NvLatencyMarkerParamsV1 mp{};
    mp.version = DX12_MAKE_NVAPI_VER(NvLatencyMarkerParamsV1, 1);
    mp.frameID = frameId;
    mp.markerType = static_cast<NvU32>(marker);
    NvAPI_Status st = gReflex.pSetMarker(gReflex.device, &mp);
    if (st != kNvApiOk) {
        static bool sLogged = false;
        if (!sLogged) {
            sLogged = true;
            dbgLog("reflex: NvAPI_D3D_SetLatencyMarker(%d) status=%d", (int)marker, (int)st);
        }
    }
}

void pollNvapiLatencyLocked() {
    if (!shouldUseNvapiLocked() || !gReflex.pGetLatency) return;
    if ((++gReflex.telemetryFrameTick % 16) != 0) return;

    std::memset(&gReflex.latencyBuf, 0, sizeof(gReflex.latencyBuf));
    gReflex.latencyBuf.version = DX12_MAKE_NVAPI_VER(NvLatencyResultParamsV1, 1);
    if (gReflex.pGetLatency(gReflex.device, &gReflex.latencyBuf) != kNvApiOk) {
        return;
    }

    // Walk backwards for the newest valid frame report (index 63 is newest per NVAPI docs).
    for (int i = 63; i >= 0; --i) {
        const auto& r = gReflex.latencyBuf.frameReport[i];
        if (r.frameID == 0 || r.gpuRenderEndTime == 0) continue;
        const uint64_t startTs = (r.inputSampleTime != 0) ? r.inputSampleTime : r.simStartTime;
        if (startTs != 0 && r.gpuRenderEndTime > startTs) {
            const float pcMs = static_cast<float>(r.gpuRenderEndTime - startTs) * 0.001f;
            if (pcMs > 0.01f && pcMs < 500.0f) {
                gReflex.lastPcLatencyMs.store(pcMs, std::memory_order_relaxed);
            }
        }
        if (r.gpuFrameTimeUs > 0 && r.gpuFrameTimeUs < 500000) {
            gReflex.lastGpuTimeMs.store(static_cast<float>(r.gpuFrameTimeUs) * 0.001f, std::memory_order_relaxed);
        } else if (r.gpuRenderEndTime > r.gpuRenderStartTime) {
            const float gpuMs = static_cast<float>(r.gpuRenderEndTime - r.gpuRenderStartTime) * 0.001f;
            if (gpuMs > 0.01f && gpuMs < 500.0f) {
                gReflex.lastGpuTimeMs.store(gpuMs, std::memory_order_relaxed);
            }
        }
        break;
    }
}

void updateEma(double& ema, double sample, double alphaUp, double alphaDown) {
    const double alpha = (sample > ema) ? alphaUp : alphaDown;
    ema += alpha * (sample - ema);
}

// Non-blocking drain of completed frames using the device queue fence.
void pollCompletedGpuFrames(double nowUs) {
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
                    if (dtGpuUs > 100.0 && dtGpuUs < 200000.0) {
                        updateEma(gReflex.emaGpuFrameUs, dtGpuUs, 0.25, 0.08);
                        gReflex.lastGpuTimeMs.store(static_cast<float>(gReflex.emaGpuFrameUs * 0.001),
                            std::memory_order_relaxed);
                    }
                }
                // Alignment error: how long before/after GPU completion we submitted this frame.
                const double errUs = entry.submitTimeUs - gReflex.lastCompletedGpuTimeUs;
                if (gReflex.hasGpuSample && std::fabs(errUs) < 100000.0) {
                    updateEma(gReflex.emaAlignErrUs, errUs, 0.15, 0.10);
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

uint64_t newestInFlightFence(double& outSubmitTimeUs) {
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

bool isNvidiaAdapter(ID3D12Device* device) {
    if (!device) return false;
    LUID luid = device->GetAdapterLuid();
    ComPtr<IDXGIFactory4> factory;
    if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(&factory)))) return false;
    ComPtr<IDXGIAdapter1> adapter;
    if (FAILED(factory->EnumAdapterByLuid(luid, IID_PPV_ARGS(&adapter)))) return false;
    DXGI_ADAPTER_DESC1 desc{};
    if (FAILED(adapter->GetDesc1(&desc))) return false;
    return desc.VendorId == 0x10DE;
}

}  // namespace

void reflexInitForDevice(ID3D12Device* device) {
    std::lock_guard<std::mutex> lk(gReflex.apiMtx);
    gReflex.device = device;
    gReflex.nvapiAvailable = false;
    gReflex.nvapiFaulted = false;
    gReflex.nvapiSleepModeApplied = false;
    gReflex.nvapiReadyAtomic.store(false, std::memory_order_release);
    gReflex.nvapiFaultedAtomic.store(false, std::memory_order_release);

    if (!device) return;

    if (!isNvidiaAdapter(device)) {
        dbgLogInfo("reflex: non-NVIDIA adapter detected; vendor-neutral software scheduler ready");
        return;
    }

    if (!gReflex.nvapiModule) {
        gReflex.nvapiModule = LoadLibraryW(L"nvapi64.dll");
    }
    if (!gReflex.nvapiModule) {
        dbgLogInfo("reflex: nvapi64.dll not found; using software scheduler");
        return;
    }

    auto queryInterface = reinterpret_cast<PfnNvQueryInterface>(
        GetProcAddress(gReflex.nvapiModule, "nvapi_QueryInterface"));
    if (!queryInterface) {
        dbgLogInfo("reflex: nvapi_QueryInterface missing; using software scheduler");
        return;
    }

    gReflex.pInit = reinterpret_cast<PfnNvInitialize>(queryInterface(kNvIdInitialize));
    gReflex.pUnload = reinterpret_cast<PfnNvUnload>(queryInterface(kNvIdUnload));
    gReflex.pSetSleepMode = reinterpret_cast<PfnNvD3DSetSleepMode>(queryInterface(kNvIdD3DSetSleepMode));
    gReflex.pSleep = reinterpret_cast<PfnNvD3DSleep>(queryInterface(kNvIdD3DSleep));
    gReflex.pSetMarker = reinterpret_cast<PfnNvD3DSetMarker>(queryInterface(kNvIdD3DSetLatencyMarker));
    gReflex.pGetLatency = reinterpret_cast<PfnNvD3DGetLatency>(queryInterface(kNvIdD3DGetLatency));

    if (!gReflex.pInit || !gReflex.pSetSleepMode || !gReflex.pSleep || !gReflex.pSetMarker) {
        dbgLogInfo("reflex: NVAPI Reflex entrypoints unavailable; using software scheduler");
        return;
    }

    if (!gReflex.nvapiInitialized) {
        NvAPI_Status st = gReflex.pInit();
        if (st != kNvApiOk) {
            dbgLogInfo("reflex: NvAPI_Initialize failed status=%d; using software scheduler", (int)st);
            return;
        }
        gReflex.nvapiInitialized = true;
    }

    gReflex.nvapiAvailable = true;
    gReflex.nvapiReadyAtomic.store(true, std::memory_order_release);
    dbgLogInfo("reflex: native NVIDIA Reflex (NVAPI) ready (getLatency=%d)", gReflex.pGetLatency ? 1 : 0);

    if (gReflex.mode.load(std::memory_order_relaxed) != 0) {
        applyNvapiSleepModeLocked(/*force=*/true);
        gReflex.latencyRevision.fetch_add(1, std::memory_order_release);
    }
}

void reflexDetachDevice() {
    std::lock_guard<std::mutex> lk(gReflex.apiMtx);
    if (gReflex.nvapiAvailable && gReflex.device && gReflex.pSetSleepMode && gReflex.nvapiSleepModeApplied) {
        NvSetSleepModeParamsV1 off{};
        off.version = DX12_MAKE_NVAPI_VER(NvSetSleepModeParamsV1, 1);
        gReflex.pSetSleepMode(gReflex.device, &off);
    }
    gReflex.nvapiSleepModeApplied = false;
    gReflex.nvapiAvailable = false;
    gReflex.nvapiReadyAtomic.store(false, std::memory_order_release);
    gReflex.device = nullptr;
}

void reflexShutdown() {
    reflexDetachDevice();
    std::lock_guard<std::mutex> lk(gReflex.apiMtx);
    if (gReflex.nvapiInitialized && gReflex.pUnload) {
        gReflex.pUnload();
        gReflex.nvapiInitialized = false;
    }
    if (gReflex.nvapiModule) {
        FreeLibrary(gReflex.nvapiModule);
        gReflex.nvapiModule = nullptr;
    }
    gReflex.pInit = nullptr;
    gReflex.pUnload = nullptr;
    gReflex.pSetSleepMode = nullptr;
    gReflex.pSleep = nullptr;
    gReflex.pSetMarker = nullptr;
    gReflex.pGetLatency = nullptr;
}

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
        gReflex.lastCapLimit = 0;
    }

    std::lock_guard<std::mutex> lk(gReflex.apiMtx);
    if (gReflex.nvapiAvailable && !gReflex.nvapiFaulted && gReflex.device) {
        applyNvapiSleepModeLocked(/*force=*/false);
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
    return isNvapiUsable();
}

bool reflexIsNvapiActive() {
    return gReflex.mode.load(std::memory_order_acquire) != 0
        && gReflex.backend.load(std::memory_order_acquire) == 0
        && isNvapiUsable();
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
        applyNvapiSleepModeLocked(/*force=*/false);
        if (shouldUseNvapiLocked() && gReflex.pSleep) {
            NvAPI_Status st = gReflex.pSleep(gReflex.device);
            if (st != kNvApiOk) {
                dbgLog("reflex: NvAPI_D3D_Sleep failed status=%d; switching to software scheduler", (int)st);
                gReflex.nvapiFaulted = true;
                gReflex.nvapiFaultedAtomic.store(true, std::memory_order_release);
                gReflex.latencyRevision.fetch_add(1, std::memory_order_release);
            } else {
                const uint64_t fid = gReflex.frameCounter.fetch_add(1, std::memory_order_relaxed) + 1;
                gReflex.activeFrameId.store(fid, std::memory_order_release);
                emitNvapiMarkerLocked(REFLEX_MARKER_SIMULATION_START, fid);
                pollNvapiLatencyLocked();
                return;
            }
        }
    }

    // ---- Vendor-neutral Low-Latency Software Scheduler ----
    const double now0Us = qpcNowUs();
    pollCompletedGpuFrames(now0Us);

    // 1. Just-in-time GPU queue alignment sleep.
    double submitUs = 0.0;
    const uint64_t inFlightFence = newestInFlightFence(submitUs);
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
    }

    const double desiredSleepUs = std::max(jitSleepUs, capSleepUs);
    if (desiredSleepUs > 10.0) {
        sleepPreciseUs(desiredSleepUs);
    }

    const double wakeUs = qpcNowUs();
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

void reflexMark(ReflexMarkerType marker) {
    const uint64_t fid = gReflex.activeFrameId.load(std::memory_order_acquire);
    if (fid == 0) return;
    reflexMarkForFrame(marker, fid);
}

void reflexMarkForFrame(ReflexMarkerType marker, uint64_t frameId) {
    if (frameId == 0 || !reflexIsActive()) return;
    if (reflexIsNvapiActive()) {
        std::lock_guard<std::mutex> lk(gReflex.apiMtx);
        emitNvapiMarkerLocked(marker, frameId);
    }
}

uint64_t reflexOnCommandsReady() {
    const uint64_t fid = gReflex.activeFrameId.load(std::memory_order_acquire);
    if (fid == 0) return 0;

    gReflex.submittedFrameId.store(fid, std::memory_order_release);

    if (reflexIsNvapiActive()) {
        std::lock_guard<std::mutex> lk(gReflex.apiMtx);
        emitNvapiMarkerLocked(REFLEX_MARKER_RENDERSUBMIT_END, fid);
    } else if (gReflex.currentSimStartUs > 0.0) {
        const double nowUs = qpcNowUs();
        const double preSubmitUs = nowUs - gReflex.currentSimStartUs;
        if (preSubmitUs > 50.0 && preSubmitUs < 200000.0) {
            updateEma(gReflex.emaCpuPreSubmitUs, preSubmitUs, 0.25, 0.08);
        }
    }
    return fid;
}

uint64_t reflexSubmittedFrameId() {
    return gReflex.submittedFrameId.load(std::memory_order_acquire);
}

void reflexRecordSubmitFence(uint64_t frameId, uint64_t fenceValue) {
    if (fenceValue == 0) return;
    const double nowUs = qpcNowUs();
    std::lock_guard<std::mutex> lk(gReflex.ringMtx);
    InFlightFrame& slot = gReflex.ring[gReflex.ringHead];
    slot.frameId = frameId;
    slot.fenceValue = fenceValue;
    slot.submitTimeUs = nowUs;
    slot.completed = false;
    gReflex.ringHead = (gReflex.ringHead + 1) % ReflexState::kRingSize;
}

std::string reflexStatusText() {
    const int mode = gReflex.mode.load(std::memory_order_relaxed);
    const int backend = gReflex.backend.load(std::memory_order_relaxed);
    const bool nvReady = isNvapiUsable();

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
