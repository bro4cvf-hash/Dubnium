// Internal state and helpers shared across xess_render*.cpp translation units.
#pragma once

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <mutex>
#include <string>

#include "xess.h"
#include "xess_d3d12.h"

#include "dx12_device.h"
#include "xess_render.h"

namespace dx12mc {

// ---------------------------------------------------------------------------
// 动态加载的 XeSS API
// ---------------------------------------------------------------------------

struct XessApi {
    HMODULE module = nullptr;
    bool loadTried = false;
    bool loadFailed = false;

    decltype(&xessGetVersion) getVersion = nullptr;
    decltype(&xessD3D12CreateContext) createContext = nullptr;
    decltype(&xessD3D12Init) init = nullptr;
    decltype(&xessD3D12Execute) execute = nullptr;
    decltype(&xessDestroyContext) destroyContext = nullptr;
    decltype(&xessGetInputResolution) getInputResolution = nullptr;
    decltype(&xessSetLoggingCallback) setLoggingCallback = nullptr;
    decltype(&xessIsOptimalDriver) isOptimalDriver = nullptr;
};

struct XessOutputTexture {
    ComPtr<ID3D12Resource> tex;
    UINT w = 0, h = 0;
    DXGI_FORMAT fmt = DXGI_FORMAT_UNKNOWN;
};

extern XessApi gXessApi;
extern XessConfig gXessCfg;
extern std::string gXessStatus;

extern xess_context_handle_t gXessContext;
extern bool gXessContextCreateFailed;
extern bool gXessInitialized;
extern UINT gXessOutW;
extern UINT gXessOutH;
extern int gXessInitQuality;
extern bool gXessNeedsReset;

extern XessOutputTexture gXessOutputs[kCommandRingSize];
extern std::mutex gXessMtx;

void xessLogCallback(const char* message, xess_logging_level_t level);
std::string xessResultText(xess_result_t r);
xess_quality_settings_t xessMapQuality(int q);
bool xessEnsureLibrary();
ID3D12Resource* xessCreateTex2D(DXGI_FORMAT fmt, UINT w, UINT h, std::string& err);
void xessReleaseOutputs();
bool xessEnsureOutputs(DXGI_FORMAT fmt, UINT w, UINT h, std::string& err);
void xessDestroyContextLocked();
bool xessEnsureContext(UINT outW, UINT outH, std::string& err);

}  // namespace dx12mc
