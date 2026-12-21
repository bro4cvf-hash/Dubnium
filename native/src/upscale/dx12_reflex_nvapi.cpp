// NVIDIA Reflex (NVAPI) dynamic loader, sleep mode, markers, and telemetry.

#include "dx12_reflex_internal.h"

#include <cstring>

namespace dx12mc {

ReflexState gReflex;

bool reflexShouldUseNvapiLocked() {
    const int m = gReflex.mode.load(std::memory_order_relaxed);
    const int b = gReflex.backend.load(std::memory_order_relaxed);
    return m != 0 && b == 0 && gReflex.nvapiAvailable && !gReflex.nvapiFaulted && gReflex.device != nullptr;
}

void reflexApplyNvapiSleepModeLocked(bool force) {
    if (!gReflex.nvapiAvailable || gReflex.nvapiFaulted || !gReflex.device || !gReflex.pSetSleepMode) {
        return;
    }
    const int m = gReflex.mode.load(std::memory_order_relaxed);
    const int b = gReflex.backend.load(std::memory_order_relaxed);
    const bool enable = (m != 0 && b == 0);
    const bool boost = (enable && m == 2);
    const uint32_t minIntervalUs = enable ? reflexFpsLimitToIntervalUs(gReflex.fpsLimit.load(std::memory_order_relaxed)) : 0u;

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

void reflexEmitNvapiMarkerLocked(ReflexMarkerType marker, uint64_t frameId) {
    if (!reflexShouldUseNvapiLocked() || !gReflex.pSetMarker || frameId == 0) return;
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

void reflexPollNvapiLatencyLocked() {
    if (!reflexShouldUseNvapiLocked() || !gReflex.pGetLatency) return;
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

static bool isNvidiaAdapter(ID3D12Device* device) {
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
        reflexApplyNvapiSleepModeLocked(/*force=*/true);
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

}  // namespace dx12mc
