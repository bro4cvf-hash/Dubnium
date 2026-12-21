// Intel XeSS 运行时加载、context 生命周期与输出纹理管理。

#include "xess_render_internal.h"

#include <algorithm>
#include <cstdio>
#include <type_traits>

namespace dx12mc {

// ---------------------------------------------------------------------------
// 共享状态定义
// ---------------------------------------------------------------------------

XessApi gXessApi;

XessConfig gXessCfg;
std::string gXessStatus = "XeSS: 未初始化";

xess_context_handle_t gXessContext = nullptr;
bool gXessContextCreateFailed = false;
bool gXessInitialized = false;
UINT gXessOutW = 0, gXessOutH = 0;
int gXessInitQuality = -1;
bool gXessNeedsReset = true;

XessOutputTexture gXessOutputs[kCommandRingSize];
std::mutex gXessMtx;

// ---------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------

static std::wstring moduleDirectory() {
    HMODULE mod = nullptr;
    if (!GetModuleHandleExW(
            GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS
                | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
            reinterpret_cast<LPCWSTR>(&moduleDirectory), &mod)) {
        return std::wstring();
    }
    wchar_t path[MAX_PATH] = {};
    const DWORD n = GetModuleFileNameW(mod, path, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) return std::wstring();
    std::wstring full(path, n);
    const size_t slash = full.find_last_of(L"\\/");
    return slash == std::wstring::npos ? std::wstring() : full.substr(0, slash);
}

void xessLogCallback(const char* message, xess_logging_level_t level) {
    if (!message) return;
    if (level >= XESS_LOGGING_LEVEL_WARNING) {
        dbgLog("XeSS[%d]: %s", (int)level, message);
    } else {
        dbgLogDebug("XeSS[%d]: %s", (int)level, message);
    }
}

std::string xessResultText(xess_result_t r) {
    switch (r) {
        case XESS_RESULT_SUCCESS: return "success";
        case XESS_RESULT_WARNING_NONEXISTING_FOLDER: return "warning: nonexisting folder";
        case XESS_RESULT_WARNING_OLD_DRIVER: return "warning: old driver";
        case XESS_RESULT_ERROR_UNSUPPORTED_DEVICE: return "unsupported device (SM 6.4 required)";
        case XESS_RESULT_ERROR_UNSUPPORTED_DRIVER: return "unsupported driver";
        case XESS_RESULT_ERROR_UNINITIALIZED: return "uninitialized";
        case XESS_RESULT_ERROR_INVALID_ARGUMENT: return "invalid argument";
        case XESS_RESULT_ERROR_DEVICE_OUT_OF_MEMORY: return "device out of memory";
        case XESS_RESULT_ERROR_DEVICE: return "device error";
        case XESS_RESULT_ERROR_NOT_IMPLEMENTED: return "not implemented";
        case XESS_RESULT_ERROR_INVALID_CONTEXT: return "invalid context";
        case XESS_RESULT_ERROR_OPERATION_IN_PROGRESS: return "operation in progress";
        case XESS_RESULT_ERROR_UNSUPPORTED: return "unsupported";
        case XESS_RESULT_ERROR_CANT_LOAD_LIBRARY: return "cannot load library";
        case XESS_RESULT_ERROR_WRONG_CALL_ORDER: return "wrong call order";
        default: {
            char buf[32];
            std::snprintf(buf, sizeof(buf), "error %d", (int)r);
            return buf;
        }
    }
}

xess_quality_settings_t xessMapQuality(int q) {
    switch (q) {
        case 0: return XESS_QUALITY_SETTING_AA;
        case 2: return XESS_QUALITY_SETTING_BALANCED;
        case 3: return XESS_QUALITY_SETTING_PERFORMANCE;
        case 4: return XESS_QUALITY_SETTING_ULTRA_PERFORMANCE;
        default: return XESS_QUALITY_SETTING_QUALITY;
    }
}

bool xessEnsureLibrary() {
    std::lock_guard<std::mutex> lk(gXessMtx);
    if (gXessApi.module) return true;
    if (gXessApi.loadTried) return false;
    gXessApi.loadTried = true;

    const std::wstring dir = moduleDirectory();
    const std::wstring local = dir.empty() ? std::wstring(L"libxess.dll")
                                           : dir + L"\\libxess.dll";
    HMODULE module = LoadLibraryW(local.c_str());
    if (!module) {
        // 回退到系统搜索路径（PATH / 进程目录）。
        module = LoadLibraryW(L"libxess.dll");
    }
    if (!module) {
        gXessApi.loadFailed = true;
        gXessStatus = "XeSS: 未找到 libxess.dll（放到 dx12mod/ 后重启）";
        dbgLog("XeSS: LoadLibrary failed (err=%lu)", GetLastError());
        return false;
    }

    auto resolve = [&](auto& fn, const char* name) {
        fn = reinterpret_cast<std::remove_reference_t<decltype(fn)>>(
            GetProcAddress(module, name));
        return fn != nullptr;
    };

    bool ok = true;
    ok = resolve(gXessApi.getVersion, "xessGetVersion") && ok;
    ok = resolve(gXessApi.createContext, "xessD3D12CreateContext") && ok;
    ok = resolve(gXessApi.init, "xessD3D12Init") && ok;
    ok = resolve(gXessApi.execute, "xessD3D12Execute") && ok;
    ok = resolve(gXessApi.destroyContext, "xessDestroyContext") && ok;
    ok = resolve(gXessApi.getInputResolution, "xessGetInputResolution") && ok;
    // 可选接口：缺失不影响超分。
    resolve(gXessApi.setLoggingCallback, "xessSetLoggingCallback");
    resolve(gXessApi.isOptimalDriver, "xessIsOptimalDriver");

    if (!ok) {
        FreeLibrary(module);
        gXessApi.module = nullptr;
        gXessApi.loadFailed = true;
        gXessStatus = "XeSS: libxess.dll 缺少必需导出";
        dbgLog("XeSS: libxess.dll missing required exports");
        return false;
    }

    gXessApi.module = module;
    gXessStatus = "XeSS: libxess.dll 已加载";
    dbgLog("XeSS: libxess.dll loaded from %ls", local.c_str());
    return true;
}

ID3D12Resource* xessCreateTex2D(DXGI_FORMAT fmt, UINT w, UINT h, std::string& err) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        err = "XeSS: device not initialized";
        return nullptr;
    }
    D3D12_RESOURCE_DESC desc{};
    desc.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    desc.Width = std::max(1u, w);
    desc.Height = std::max(1u, h);
    desc.DepthOrArraySize = 1;
    desc.MipLevels = 1;
    desc.Format = fmt;
    desc.SampleDesc.Count = 1;
    desc.Flags = D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS;

    D3D12_HEAP_PROPERTIES heap{};
    heap.Type = D3D12_HEAP_TYPE_DEFAULT;

    ID3D12Resource* res = nullptr;
    HRESULT hr = dc.device->CreateCommittedResource(&heap, D3D12_HEAP_FLAG_NONE,
        &desc, D3D12_RESOURCE_STATE_COMMON, nullptr, IID_PPV_ARGS(&res));
    if (FAILED(hr)) {
        char buf[32];
        std::snprintf(buf, sizeof(buf), "0x%08x", (unsigned)hr);
        err = std::string("XeSS: CreateCommittedResource failed ") + buf;
        return nullptr;
    }
    return res;
}

void xessReleaseOutputs() {
    for (auto& o : gXessOutputs) {
        o.tex.Reset();
        o.w = o.h = 0;
        o.fmt = DXGI_FORMAT_UNKNOWN;
    }
}

bool xessEnsureOutputs(DXGI_FORMAT fmt, UINT w, UINT h, std::string& err) {
    bool needCreate = false;
    for (const auto& o : gXessOutputs) {
        if (!o.tex || o.w != w || o.h != h || o.fmt != fmt) {
            needCreate = true;
            break;
        }
    }
    if (!needCreate) return true;

    // 旧纹理可能仍被前几帧的 GPU 命令引用，重建前必须等 GPU 空闲。
    std::string waitErr;
    if (!deviceWaitIdle(waitErr)) {
        err = "XeSS: deviceWaitIdle before output recreate failed: " + waitErr;
        return false;
    }
    xessReleaseOutputs();
    for (auto& o : gXessOutputs) {
        o.tex.Attach(xessCreateTex2D(fmt, w, h, err));
        if (!o.tex) return false;
        o.w = w;
        o.h = h;
        o.fmt = fmt;
    }
    dbgLog("XeSS: output textures created %ux%u fmt=%d", w, h, (int)fmt);
    return true;
}

void xessDestroyContextLocked() {
    if (gXessContext && gXessApi.destroyContext) {
        gXessApi.destroyContext(gXessContext);
    }
    gXessContext = nullptr;
    gXessInitialized = false;
    gXessOutW = gXessOutH = 0;
    gXessInitQuality = -1;
}

// 确保 context 已按当前输出尺寸/质量档初始化。
bool xessEnsureContext(UINT outW, UINT outH, std::string& err) {
    std::lock_guard<std::mutex> lk(gXessMtx);
    if (gXessContextCreateFailed) {
        err = gXessStatus;
        return false;
    }
    if (gXessContext && gXessInitialized && gXessOutW == outW && gXessOutH == outH
        && gXessInitQuality == gXessCfg.quality) {
        return true;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) {
        err = "XeSS: device not initialized";
        return false;
    }

    // 重新初始化前必须保证没有仍在执行的 XeSS 命令。
    if (gXessContext) {
        std::string waitErr;
        if (!deviceWaitIdle(waitErr)) {
            err = "XeSS: deviceWaitIdle before re-init failed: " + waitErr;
            return false;
        }
        xessDestroyContextLocked();
    }

    if (!gXessContext) {
        xess_context_handle_t ctx = nullptr;
        xess_result_t r = gXessApi.createContext(dc.device.Get(), &ctx);
        if (r != XESS_RESULT_SUCCESS || !ctx) {
            gXessContextCreateFailed = true;
            gXessStatus = std::string("XeSS: 创建 context 失败（")
                + xessResultText(r) + "）";
            dbgLog("XeSS: xessD3D12CreateContext failed: %s", xessResultText(r).c_str());
            err = gXessStatus;
            return false;
        }
        gXessContext = ctx;
        if (gXessApi.setLoggingCallback) {
            gXessApi.setLoggingCallback(gXessContext, XESS_LOGGING_LEVEL_WARNING, xessLogCallback);
        }
        if (gXessApi.isOptimalDriver && gXessApi.isOptimalDriver(gXessContext)
                == XESS_RESULT_WARNING_OLD_DRIVER) {
            dbgLog("XeSS: driver may be older than recommended");
        }
    }

    xess_d3d12_init_params_t params{};
    params.outputResolution.x = std::max(1u, outW);
    params.outputResolution.y = std::max(1u, outH);
    params.qualitySetting = xessMapQuality(gXessCfg.quality);
    params.initFlags = XESS_INIT_FLAG_INVERTED_DEPTH | XESS_INIT_FLAG_LDR_INPUT_COLOR;
    params.creationNodeMask = 1;
    params.visibleNodeMask = 1;

    dbgLog("XeSS: initializing context out=%ux%u quality=%d (may take a moment)",
        outW, outH, gXessCfg.quality);
    xess_result_t r = gXessApi.init(gXessContext, &params);
    if (r != XESS_RESULT_SUCCESS) {
        gXessStatus = std::string("XeSS: 初始化失败（") + xessResultText(r) + "）";
        dbgLog("XeSS: xessD3D12Init failed: %s", xessResultText(r).c_str());
        xessDestroyContextLocked();
        err = gXessStatus;
        return false;
    }

    gXessInitialized = true;
    gXessOutW = outW;
    gXessOutH = outH;
    gXessInitQuality = gXessCfg.quality;
    gXessNeedsReset = true;
    gXessStatus = "XeSS: 已就绪";
    dbgLog("XeSS: context initialized out=%ux%u quality=%d", outW, outH, gXessCfg.quality);
    return true;
}

}  // namespace dx12mc
