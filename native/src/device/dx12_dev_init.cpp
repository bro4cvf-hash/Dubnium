#include "dx12_device_internal.h"
#pragma comment(lib, "winmm.lib")

namespace dx12mc {
namespace dev {

// Defined in dx12_dev_logging.cpp / dx12_dev_destroy.cpp.
extern DWORD gInfoQueueCookie;
void CALLBACK dx12DebugMessageCallback(D3D12_MESSAGE_CATEGORY category,
    D3D12_MESSAGE_SEVERITY severity, D3D12_MESSAGE_ID id,
    LPCSTR description, void* context);
bool initCopyQueue(ID3D12Device* device);

std::atomic<bool> gTimerPeriodSet{false};

}  // namespace dev

using namespace dev;

bool ensureDevice(std::string& errorOut) {
    installCrashHandlerOnce();
    // P6 修复：guard 必须同时校验描述符堆齐备。堆全建成功才视为初始化完成。
    if (gCtx.device && gCtx.srvHeap && gCtx.srvCpuHeap && gCtx.rtvHeap &&
        gCtx.frameRtvHeap && gCtx.dsvHeap && gCtx.samplerHeap && gCtx.drawHeap) return true;

    // 诊断：D3D12 调试层默认关闭；设 DX12_DEBUG_LAYER=1 重新启用。
    bool debugEnabled = false;
    const char* dbgLayerEnv = std::getenv("DX12_DEBUG_LAYER");
    if (dbgLayerEnv && dbgLayerEnv[0] == '1') {
        ComPtr<ID3D12Debug> debug;
        if (SUCCEEDED(D3D12GetDebugInterface(IID_PPV_ARGS(&debug)))) {
            debug->EnableDebugLayer();
            debugEnabled = true;
        }
    }
    const char* dredEnv = std::getenv("DX12_DRED");
    if (dredEnv && dredEnv[0] == '1') {
        ComPtr<ID3D12DeviceRemovedExtendedDataSettings> dredSettings;
        if (SUCCEEDED(D3D12GetDebugInterface(IID_PPV_ARGS(&dredSettings)))) {
            dredSettings->SetAutoBreadcrumbsEnablement(D3D12_DRED_ENABLEMENT_FORCED_ON);
            dredSettings->SetPageFaultEnablement(D3D12_DRED_ENABLEMENT_FORCED_ON);
            dbgLog("DRED enabled (auto-breadcrumbs + page-fault)");
        }
    }

    const D3D_FEATURE_LEVEL levels[] = {
        // P66：优先请求 FL 12_2（DX12 Ultimate），不支持时逐级回退。
        D3D_FEATURE_LEVEL_12_2,
        D3D_FEATURE_LEVEL_12_1, D3D_FEATURE_LEVEL_12_0,
        D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0,
    };
    // 优先通过 IDXGIFactory6 选择高性能硬件适配器，跳过软件渲染器（WARP）。
    ComPtr<IDXGIAdapter> preferredAdapter;
    {
        ComPtr<IDXGIFactory6> factory6;
        if (SUCCEEDED(CreateDXGIFactory1(IID_PPV_ARGS(&factory6)))) {
            for (UINT i = 0; ; ++i) {
                ComPtr<IDXGIAdapter1> cand;
                if (FAILED(factory6->EnumAdapterByGpuPreference(
                        i, DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE, IID_PPV_ARGS(&cand)))) {
                    break;
                }
                DXGI_ADAPTER_DESC1 ad1{};
                if (FAILED(cand->GetDesc1(&ad1))) continue;
                if ((ad1.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) != 0) continue;
                preferredAdapter = cand;
                break;
            }
        }
    }

    auto tryCreateAtLevels = [&](IUnknown* adapterUnk, ComPtr<ID3D12Device>& outDev) {
        for (auto level : levels) {
            if (SUCCEEDED(D3D12CreateDevice(adapterUnk, level, IID_PPV_ARGS(&outDev)))) {
                gCtx.featureLevel = level;
                return true;
            }
        }
        return false;
    };

    ComPtr<ID3D12Device> device;
    if (preferredAdapter) {
        tryCreateAtLevels(preferredAdapter.Get(), device);
    }
    if (!device) {
        tryCreateAtLevels(nullptr, device);
    }
    if (!device && debugEnabled) {
        // 部分系统缺少 SDK 调试层：回退到无调试层重试。
        debugEnabled = false;
        if (preferredAdapter) {
            tryCreateAtLevels(preferredAdapter.Get(), device);
        }
        if (!device) {
            tryCreateAtLevels(nullptr, device);
        }
    }
    if (!device) {
        errorOut = "D3D12CreateDevice failed at all feature levels";
        return false;
    }
    gCtx.device = device;
    gCtx.adapterName = queryAdapterName(device.Get());
    // NGX（DLSS）接入层：记录设备并在已配置 App ID 时尝试初始化。
    ngxInitForDevice(device.Get());
    // Reflex AntiLag: probe native NVIDIA Reflex (NVAPI) and bind device.
    reflexInitForDevice(device.Get());
    // P66：探测 DX12 Ultimate（FL 12_2）能力。
    {
        D3D12_FEATURE_DATA_D3D12_OPTIONS5 opts5{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS5,
                &opts5, sizeof(opts5)))) {
            gCtx.raytracingTier = (int)opts5.RaytracingTier;
        }
        D3D12_FEATURE_DATA_D3D12_OPTIONS7 opts7{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS7,
                &opts7, sizeof(opts7)))) {
            gCtx.meshShaderTier = (int)opts7.MeshShaderTier;
            gCtx.samplerFeedbackTier = (int)opts7.SamplerFeedbackTier;
        }
        // VRS 的能力位在 OPTIONS6。
        D3D12_FEATURE_DATA_D3D12_OPTIONS6 opts6{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS6,
                &opts6, sizeof(opts6)))) {
            gCtx.vrsTier = (int)opts6.VariableShadingRateTier;
        }
        if (gCtx.raytracingTier >= (int)D3D12_RAYTRACING_TIER_1_0) {
            device.As(&gCtx.device5);
        }
        int fl = (int)gCtx.featureLevel;
        const char* meshText = gCtx.meshShaderTier > 0 ? "1" : "none";
        const char* sfText = gCtx.samplerFeedbackTier >= 100 ? "1.0"
                           : (gCtx.samplerFeedbackTier >= 90 ? "0.9" : "none");
        dbgLog("device: FL %d_%d, DXR tier %d.%d (device5=%d), mesh shader tier %s, "
               "VRS tier %d, sampler feedback tier %s",
            (fl >> 12) & 0xF, (fl >> 8) & 0xF,
            gCtx.raytracingTier / 10, gCtx.raytracingTier % 10,
            gCtx.device5 ? 1 : 0, meshText, gCtx.vrsTier, sfText);
        if (gCtx.raytracingTier == 0) {
            dbgLog("device: DXR not supported by this adapter/runtime");
        } else if (!gCtx.device5) {
            dbgLog("device: DXR tier %d reported but ID3D12Device5 unavailable",
                gCtx.raytracingTier);
        }
        // Probe Enhanced Barriers (Options12) & Work Graphs (Options21) — log only.
        int enhancedBarriers = -1;
        int workGraphsTier = -1;
#if defined(__ID3D12GraphicsCommandList7_INTERFACE_DEFINED__)
        D3D12_FEATURE_DATA_D3D12_OPTIONS12 opts12{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS12,
                &opts12, sizeof(opts12)))) {
            enhancedBarriers = opts12.EnhancedBarriersSupported ? 1 : 0;
        }
#endif
#if defined(__ID3D12Device14_INTERFACE_DEFINED__)
        D3D12_FEATURE_DATA_D3D12_OPTIONS21 opts21{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS21,
                &opts21, sizeof(opts21)))) {
            workGraphsTier = (int)opts21.WorkGraphsTier;
        }
#endif
        dbgLog("device: enhancedBarriers=%d workGraphsTier=%d",
            enhancedBarriers, workGraphsTier);
    }
    // 存储与 device 绑定的 DXGI adapter，查询专用显存、ResourceBindingTier 与 UMA 状态。
    {
        LUID luid = device->GetAdapterLuid();
        gCtx.adapterLuid = luid;
        ComPtr<IDXGIFactory4> tmpFactory;
        if (SUCCEEDED(CreateDXGIFactory1(IID_PPV_ARGS(&tmpFactory)))) {
            tmpFactory->EnumAdapterByLuid(luid, IID_PPV_ARGS(&gCtx.adapter));
        }
        if (gCtx.adapter) {
            gCtx.adapter.As(&gAdapter3);
            DXGI_ADAPTER_DESC ad{};
            if (SUCCEEDED(gCtx.adapter->GetDesc(&ad))) {
                gCtx.dedicatedVramBytes = static_cast<UINT64>(ad.DedicatedVideoMemory);
            }
            ComPtr<IDXGIOutput> firstOutput;
            const HRESULT outHr = gCtx.adapter->EnumOutputs(0, &firstOutput);
            gCtx.isHybridAdapter = (outHr == DXGI_ERROR_NOT_FOUND);
        }
        D3D12_FEATURE_DATA_D3D12_OPTIONS opts0{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_D3D12_OPTIONS,
                &opts0, sizeof(opts0)))) {
            gCtx.resourceBindingTier = (int)opts0.ResourceBindingTier;
            gCtx.resourceHeapTier = opts0.ResourceHeapTier;
        }
        // Diagnostic downgrade-only override (never raises above hardware tier).
        if (const char* forceTierEnv = std::getenv("DX12_FORCE_BINDING_TIER")) {
            const int forcedTier = (forceTierEnv[0] == '1' && forceTierEnv[1] == '\0') ? 1
                                 : (forceTierEnv[0] == '2' && forceTierEnv[1] == '\0') ? 2
                                 : 0;
            if (forcedTier > 0) {
                const int hwTier = gCtx.resourceBindingTier;
                gCtx.resourceBindingTier = std::min(gCtx.resourceBindingTier, forcedTier);
                dbgLog("device: DX12_FORCE_BINDING_TIER=%d applied (hwTier=%d -> effectiveTier=%d)",
                    forcedTier, hwTier, gCtx.resourceBindingTier);
            }
        }
        D3D12_FEATURE_DATA_ARCHITECTURE1 arch1{};
        if (SUCCEEDED(device->CheckFeatureSupport(D3D12_FEATURE_ARCHITECTURE1,
                &arch1, sizeof(arch1)))) {
            gCtx.isUma = arch1.UMA != FALSE;
        }
        const UINT64 lowVramThreshold = 2560ull * 1024ull * 1024ull;  // 2.5 GiB
        bool lowVram = gCtx.dedicatedVramBytes > 0 && gCtx.dedicatedVramBytes <= lowVramThreshold;
        if (const char* forceLowVramEnv = std::getenv("DX12_FORCE_LOW_VRAM")) {
            if (forceLowVramEnv[0] == '1' && forceLowVramEnv[1] == '\0') {
                lowVram = true;
                dbgLog("device: DX12_FORCE_LOW_VRAM=1 applied (actualVram=%lluMB)",
                    static_cast<unsigned long long>(gCtx.dedicatedVramBytes / (1024ull * 1024ull)));
            }
        }
        const size_t baseCap = lowVram ? kMaxFreeBufferBytesLowVram : kMaxFreeBufferBytesDefault;
        gBaseFreeBufferBytes.store(baseCap, std::memory_order_relaxed);
        gMaxFreeBufferBytes.store(baseCap, std::memory_order_relaxed);
        const char* dbgShaderEnv = std::getenv("DX12_SHADER_DEBUG");
        const bool debugShaders = (dbgShaderEnv && dbgShaderEnv[0] == '1');
        psocache::init(gCtx.device.Get(), gCtx.adapter.Get(), nullptr, debugShaders);
        gHeapPool.init(gCtx.device.Get(), gCtx.adapter.Get(), gCtx.isUma,
            gCtx.dedicatedVramBytes, gCtx.resourceHeapTier);
        ensureDestroyerStarted();
        dbgLog("device: adapter=%s vram=%lluMB bindingTier=%d uma=%d hybrid=%d freePoolCap=%zuMB",
            gCtx.adapterName.c_str(),
            (unsigned long long)(gCtx.dedicatedVramBytes / (1024ull * 1024ull)),
            gCtx.resourceBindingTier,
            gCtx.isUma ? 1 : 0,
            gCtx.isHybridAdapter ? 1 : 0,
            gMaxFreeBufferBytes.load(std::memory_order_relaxed) / (1024ull * 1024ull));
    }
    // 取 InfoQueue（调试层启用后可用）并注册同步消息回调。
    if (debugEnabled) {
        if (FAILED(device->QueryInterface(IID_PPV_ARGS(&gCtx.infoQueue)))) {
            gCtx.infoQueue = nullptr;
        }
        if (gCtx.infoQueue) {
            ComPtr<ID3D12InfoQueue1> iq1;
            if (SUCCEEDED(gCtx.infoQueue.As(&iq1)) && iq1) {
                if (FAILED(iq1->RegisterMessageCallback(&dx12DebugMessageCallback,
                        D3D12_MESSAGE_CALLBACK_FLAG_NONE, nullptr, &gInfoQueueCookie))) {
                    dbgLog("infoQueue: RegisterMessageCallback failed");
                } else {
                    dbgLogInfo("infoQueue: message callback registered cookie=%lu",
                        (unsigned long)gInfoQueueCookie);
                }
            }
        }
    }

    // 命令队列（P3 提交用）
    D3D12_COMMAND_QUEUE_DESC qd{};
    qd.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    if (FAILED(device->CreateCommandQueue(&qd, IID_PPV_ARGS(&gCtx.queue)))) {
        errorOut = "CreateCommandQueue failed";
        return false;
    }
    gCtx.queue->GetTimestampFrequency(&gCtx.timestampFrequency);

    // P6：全局队列 fence（createFence token 用，见 waitForQueueFenceValue）。
    if (FAILED(device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&gCtx.queueFence)))) {
        errorOut = "CreateFence(queue) failed";
        return false;
    }

    initCopyQueue(device.Get());

    // 描述符堆
    if (!createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
            kSrvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, gCtx.srvHeap) ||
        // P6：SRV 的 CPU-only 镜像堆（CopyDescriptorsSimple 复制源必须非 SHADER_VISIBLE）
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
            kSrvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.srvCpuHeap) ||
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_RTV,
            kRtvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.rtvHeap) ||
        // P24：帧级瞬态 RTV 专用堆（与 backbuffer 持久 RTV 分离）
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_RTV,
            kFrameRtvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.frameRtvHeap) ||
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_DSV,
            kDsvHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_NONE, gCtx.dsvHeap) ||
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER,
            kSamplerHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, gCtx.samplerHeap) ||
        // P6：瞬时 draw 描述符堆（ring x4，支持三帧飞行）
        !createHeap(device.Get(), D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV,
            kDrawHeapSize, D3D12_DESCRIPTOR_HEAP_FLAG_SHADER_VISIBLE, gCtx.drawHeap)) {
        errorOut = "CreateDescriptorHeap failed";
        return false;
    }
    gCtx.srvInc = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_CBV_SRV_UAV);
    gCtx.rtvInc = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_RTV);
    gCtx.dsvInc = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_DSV);
    gCtx.samplerInc = device->GetDescriptorHandleIncrementSize(D3D12_DESCRIPTOR_HEAP_TYPE_SAMPLER);
    gCtx.drawInc = gCtx.srvInc;  // 同属 CBV_SRV_UAV 类型，增量相同
    // Wave 2B: cache drawHeap start handles & capacity to avoid per-draw driver calls.
    gCtx.drawHeapCpuStart = gCtx.drawHeap->GetCPUDescriptorHandleForHeapStart();
    gCtx.drawHeapGpuStart = gCtx.drawHeap->GetGPUDescriptorHandleForHeapStart();
    gCtx.drawHeapCapacity = kDrawHeapSize;

    // P6：ExecuteIndirect 用 command signature
    {
        D3D12_INDIRECT_ARGUMENT_DESC arg{};
        arg.Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW_INDEXED;
        D3D12_COMMAND_SIGNATURE_DESC cs{};
        cs.NumArgumentDescs = 1;
        cs.pArgumentDescs = &arg;
        cs.ByteStride = 20;  // indexCount, instanceCount, startIndexLocation, baseVertexLocation, startInstanceLocation
        if (FAILED(device->CreateCommandSignature(&cs, nullptr, IID_PPV_ARGS(&gCtx.cmdSigIndexed)))) {
            errorOut = "CreateCommandSignature(indexed) failed";
            return false;
        }
        arg.Type = D3D12_INDIRECT_ARGUMENT_TYPE_DRAW;
        cs.ByteStride = 16;  // vertexCount, instanceCount, startVertexLocation, startInstanceLocation
        if (FAILED(device->CreateCommandSignature(&cs, nullptr, IID_PPV_ARGS(&gCtx.cmdSigNonIndexed)))) {
            errorOut = "CreateCommandSignature(non-indexed) failed";
            return false;
        }
    }
    if (!gTimerPeriodSet.exchange(true, std::memory_order_acq_rel)) {
        timeBeginPeriod(1);
    }
    return true;
}

}  // namespace dx12mc
