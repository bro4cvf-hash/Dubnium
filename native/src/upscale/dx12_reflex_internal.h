// Internal state, NVAPI definitions, and helpers shared across dx12_reflex*.cpp.
#pragma once

#ifndef NOMINMAX
#define NOMINMAX
#endif

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <array>
#include <atomic>
#include <cstdint>
#include <mutex>
#if defined(_M_X64) || defined(_M_IX86)
#include <immintrin.h>
#endif

#include "dx12_device.h"
#include "dx12_reflex.h"

namespace dx12mc {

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
    double lastCapSleepUs = 0.0;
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

extern ReflexState gReflex;

inline int64_t reflexQpcFreq() {
    static const int64_t f = []() {
        LARGE_INTEGER li{};
        QueryPerformanceFrequency(&li);
        return li.QuadPart > 0 ? li.QuadPart : 10000000LL;
    }();
    return f;
}

inline double reflexQpcNowUs() {
    LARGE_INTEGER li{};
    QueryPerformanceCounter(&li);
    return (static_cast<double>(li.QuadPart) * 1000000.0) / static_cast<double>(reflexQpcFreq());
}

inline void reflexCpuPause() {
#if defined(_M_X64) || defined(_M_IX86)
    _mm_pause();
#else
    SwitchToThread();
#endif
}

inline bool reflexIsNvapiUsable() {
    return gReflex.nvapiReadyAtomic.load(std::memory_order_acquire)
        && !gReflex.nvapiFaultedAtomic.load(std::memory_order_acquire);
}

inline uint32_t reflexFpsLimitToIntervalUs(int fpsLimit) {
    if (fpsLimit <= 0 || fpsLimit >= 260) return 0u;
    return static_cast<uint32_t>(1000000.0 / static_cast<double>(fpsLimit));
}

inline void reflexUpdateEma(double& ema, double sample, double alphaUp, double alphaDown) {
    const double alpha = (sample > ema) ? alphaUp : alphaDown;
    ema += alpha * (sample - ema);
}

bool reflexShouldUseNvapiLocked();
void reflexApplyNvapiSleepModeLocked(bool force = false);
void reflexEmitNvapiMarkerLocked(ReflexMarkerType marker, uint64_t frameId);
void reflexPollNvapiLatencyLocked();
void reflexSleepPreciseUs(double sleepUs);
void reflexPollCompletedGpuFrames(double nowUs);
uint64_t reflexNewestInFlightFence(double& outSubmitTimeUs);

}  // namespace dx12mc
