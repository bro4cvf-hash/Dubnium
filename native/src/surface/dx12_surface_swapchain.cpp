#include "dx12_surface_internal.h"
#include "dx12_reflex.h"

#include <cstdio>
#include <cstdlib>

namespace dx12mc {

std::string hrText(HRESULT hr) {
    char buf[64];
    snprintf(buf, sizeof(buf), "HRESULT 0x%08lX", (unsigned long)hr);
    return buf;
}

// 把当前线程消息队列抽干 ms 毫秒。CreateSwapChainForHwnd 返回 E_ACCESSDENIED
// (0x80070005) 时多为瞬态：窗口刚由 GLFW 创建、DWM 尚未完成重定向，或被第三方
// 覆盖层/输入法短暂占用。泵消息 + 短等待后重试即可成功（本机实测偶发，重试必成）。
void pumpWindowMessages(int ms) {
    const DWORD deadline = GetTickCount() + (DWORD)(ms > 0 ? ms : 0);
    MSG msg;
    for (;;) {
        while (PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        if (GetTickCount() >= deadline) break;
        Sleep(8);
    }
}

namespace {

bool isWaitableSwapchainEnvEnabled() {
    static bool enabled = []() {
        const char* env = std::getenv("DX12_WAITABLE_SWAPCHAIN");
        if (env && env[0] == '0') return false;
        return true;
    }();
    return enabled;
}

// 动态解析 dcomp.dll 的 DCompositionCreateDevice（避免链接期依赖 dcomp.lib）。
typedef HRESULT(WINAPI* PFN_DCompositionCreateDevice)(IUnknown*, REFIID, void**);
PFN_DCompositionCreateDevice resolveDCompCreateDevice() {
    static PFN_DCompositionCreateDevice fn = []() -> PFN_DCompositionCreateDevice {
        HMODULE mod = LoadLibraryW(L"dcomp.dll");
        if (!mod) return nullptr;
        return reinterpret_cast<PFN_DCompositionCreateDevice>(
            GetProcAddress(mod, "DCompositionCreateDevice"));
    }();
    return fn;
}

// 为本 HWND 建立 DirectComposition 合成链（device/target/visual）。
bool initComposition(HWND win, SwapChainBundle& b, std::string& err) {
    PFN_DCompositionCreateDevice createDevice = resolveDCompCreateDevice();
    if (!createDevice) {
        err = "dcomp.dll / DCompositionCreateDevice unavailable";
        return false;
    }
    HRESULT hr = createDevice(nullptr, __uuidof(IDCompositionDevice),
        reinterpret_cast<void**>(b.dcompDevice.GetAddressOf()));
    if (FAILED(hr)) { err = "DCompositionCreateDevice failed " + hrText(hr); return false; }
    hr = b.dcompDevice->CreateTargetForHwnd(win, TRUE, b.dcompTarget.GetAddressOf());
    if (FAILED(hr)) { err = "IDCompositionDevice::CreateTargetForHwnd failed " + hrText(hr); return false; }
    hr = b.dcompDevice->CreateVisual(b.dcompVisual.GetAddressOf());
    if (FAILED(hr)) { err = "IDCompositionDevice::CreateVisual failed " + hrText(hr); return false; }
    hr = b.dcompTarget->SetRoot(b.dcompVisual.Get());
    if (FAILED(hr)) { err = "IDCompositionTarget::SetRoot failed " + hrText(hr); return false; }
    return true;
}

// 创建 composition swapchain 并把内容绑定到 visual 上。
bool createCompositionSwapChain(IDXGIFactory2* factory2, ID3D12CommandQueue* queue,
    UINT width, UINT height, SwapChainBundle& b, std::string& err) {
    DXGI_SWAP_CHAIN_DESC1 sd{};
    sd.Width = width > 0 ? width : 1;
    sd.Height = height > 0 ? height : 1;
    sd.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
    sd.Stereo = FALSE;
    sd.SampleDesc.Count = 1;
    sd.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sd.BufferCount = kSurfaceBufferCount;
    sd.Scaling = DXGI_SCALING_STRETCH;                 // composition 仅支持 STRETCH
    sd.SwapEffect = DXGI_SWAP_EFFECT_FLIP_SEQUENTIAL;  // composition 支持 SEQUENTIAL/DISCARD
    sd.AlphaMode = DXGI_ALPHA_MODE_PREMULTIPLIED;      // composition 不接受 UNSPECIFIED
    sd.Flags = 0;                                      // composition 不支持 ALLOW_TEARING
    HRESULT hr = factory2->CreateSwapChainForComposition(queue, &sd, nullptr, &b.swapChain);
    if (FAILED(hr)) { err = "CreateSwapChainForComposition failed " + hrText(hr); return false; }
    if (!setCompositionContent(b.dcompVisual.Get(), b.dcompDevice.Get(), b.swapChain.Get(), err))
        return false;
    b.composition = true;
    b.allowTearing = false;
    return true;
}

}  // namespace

void initWaitableObject(Dx12Surface* s) {
    if (s->frameLatencyWaitableObject) {
        CloseHandle(s->frameLatencyWaitableObject);
        s->frameLatencyWaitableObject = nullptr;
    }
    if (!s->waitableObjectEnabled || !s->swapChain) return;
    // Keep waitableObjectEnabled reflecting whether the swapchain was created with
    // DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT so ResizeBuffers matches
    // creation flags even if waitable handle initialization fails.
    // Match triple-buffered latency slack when swapchain has >= 3 backbuffers,
    // or tighten to 1 frame when Reflex AntiLag low-latency mode is active.
    constexpr UINT kDefaultMaxLatency = (kSurfaceBufferCount >= 3) ? 3u : 2u;
    const UINT targetMaxLatency = reflexDesiredMaxFrameLatency(kDefaultMaxLatency);
    HRESULT hr = s->swapChain->SetMaximumFrameLatency(targetMaxLatency);
    if (FAILED(hr)) {
        dbgLog("waitableSwapchain: SetMaximumFrameLatency(%u) failed %s; handle disabled",
            targetMaxLatency, hrText(hr).c_str());
        return;
    }
    s->frameLatencyWaitableObject = s->swapChain->GetFrameLatencyWaitableObject();
    if (!s->frameLatencyWaitableObject) {
        dbgLog("waitableSwapchain: GetFrameLatencyWaitableObject returned null; handle disabled");
    } else {
        dbgLog("waitableSwapchain: enabled (maxFrameLatency=%u)", targetMaxLatency);
    }
}

void syncWaitableFrameLatency(Dx12Surface* s) {
    if (!s || !s->waitableObjectEnabled || !s->swapChain) return;
    static thread_local uint32_t sAppliedRev = 0;
    const uint32_t rev = reflexLatencyRevision();
    if (sAppliedRev == rev) return;
    sAppliedRev = rev;
    constexpr UINT kDefaultMaxLatency = (kSurfaceBufferCount >= 3) ? 3u : 2u;
    const UINT targetMaxLatency = reflexDesiredMaxFrameLatency(kDefaultMaxLatency);
    HRESULT hr = s->swapChain->SetMaximumFrameLatency(targetMaxLatency);
    if (SUCCEEDED(hr)) {
        dbgLogInfo("waitableSwapchain: updated maxFrameLatency=%u (reflex=%d)",
            targetMaxLatency, reflexIsActive() ? 1 : 0);
    }
}

void closeWaitableObject(Dx12Surface* s) {
    if (s->frameLatencyWaitableObject) {
        CloseHandle(s->frameLatencyWaitableObject);
        s->frameLatencyWaitableObject = nullptr;
    }
}

// 解绑/绑定 composition visual 的内容。DirectComposition 会持有 swapchain 的
// backbuffer 引用，因此在 ResizeBuffers / 释放 swapchain 前必须先
// SetContent(nullptr) + Commit，否则 ResizeBuffers 返回 DXGI_ERROR_INVALID_CALL。
bool setCompositionContent(IDCompositionVisual* visual, IDCompositionDevice* dev,
    IUnknown* content, std::string& err) {
    if (!visual || !dev) { err = "composition visual/device null"; return false; }
    HRESULT hr = visual->SetContent(content);
    if (FAILED(hr)) { err = "IDCompositionVisual::SetContent failed " + hrText(hr); return false; }
    hr = dev->Commit();
    if (FAILED(hr)) { err = "IDCompositionDevice::Commit failed " + hrText(hr); return false; }
    return true;
}

// 为窗口创建 swapchain：
//   1) 首选 CreateSwapChainForHwnd：多 tier（FLIP_DISCARD±TEARING / FLIP_SEQUENTIAL）
//      并重试 3 轮（E_ACCESSDENIED 多为瞬态）；
//   2) 全部被拒时回退 CreateSwapChainForComposition + DirectComposition（不绑定 HWND）。
// reuse 非空且已是 composition 模式时直接复用其 composition 对象重建——对同一 HWND
// 重复 CreateTargetForHwnd 会返回 DCOMPOSITION_ERROR_WINDOW_ALREADY_COMPOSED。
bool createSwapChainForWindow(IDXGIFactory4* factory, ID3D12CommandQueue* queue,
    HWND win, UINT width, UINT height, const SwapChainBundle* reuse,
    SwapChainBundle& out, std::string& err) {
    static constexpr struct { DXGI_SWAP_EFFECT effect; UINT flags; const char* label; } kTiers[] = {
        { DXGI_SWAP_EFFECT_FLIP_DISCARD,    DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING, "FLIP_DISCARD+TEARING" },
        { DXGI_SWAP_EFFECT_FLIP_DISCARD,    0,                                  "FLIP_DISCARD"         },
        { DXGI_SWAP_EFFECT_FLIP_SEQUENTIAL, 0,                                  "FLIP_SEQUENTIAL"      },
    };

    if (!reuse || !reuse->composition) {
        DXGI_SWAP_CHAIN_DESC1 sd{};
        // 用调用方给的实际尺寸创建（重建 swapchain 时即为目标尺寸）。之前固定 1x1 占位，
        // 依赖 configureSurface 再 ResizeBuffers；一旦重建分支走完就再也不会 Resize，
        // 1x1 的 backbuffer 被 DWM 拉伸到整个窗口 → 纯灰屏。
        sd.Width = width > 0 ? width : 1;
        sd.Height = height > 0 ? height : 1;
        sd.Format = DXGI_FORMAT_R8G8B8A8_UNORM;
        sd.Stereo = FALSE;
        sd.SampleDesc.Count = 1;
        sd.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
        sd.BufferCount = kSurfaceBufferCount;
        sd.Scaling = DXGI_SCALING_STRETCH;
        sd.AlphaMode = DXGI_ALPHA_MODE_UNSPECIFIED;

        const int kPasses = 3;
        bool allowTearingSupported = false;
        {
            ComPtr<IDXGIFactory5> factory5;
            if (SUCCEEDED(factory->QueryInterface(IID_PPV_ARGS(&factory5)))) {
                BOOL tearing = FALSE;
                if (SUCCEEDED(factory5->CheckFeatureSupport(
                        DXGI_FEATURE_PRESENT_ALLOW_TEARING, &tearing, sizeof(tearing)))) {
                    allowTearingSupported = (tearing == TRUE);
                }
            }
        }
        HRESULT lastHr = E_FAIL;
        for (int pass = 0; pass < kPasses && !out.swapChain; ++pass) {
            if (pass > 0) {
                dbgLog("createSwapChainForWindow: all HWND tiers failed (last hr=0x%08X), "
                    "retry pass=%d (pump %dms)", (unsigned)lastHr, pass, pass * 60);
                pumpWindowMessages(pass * 60);
            }
            const bool wantWaitable = isWaitableSwapchainEnvEnabled();
            const int waitableModes = wantWaitable ? 2 : 1;
            for (int wm = 0; wm < waitableModes && !out.swapChain; ++wm) {
                const UINT extraFlag = (wantWaitable && wm == 0)
                    ? DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT : 0;
                for (const auto& tier : kTiers) {
                    if ((tier.flags & DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING) != 0 && !allowTearingSupported) {
                        continue;
                    }
                    sd.SwapEffect = tier.effect;
                    sd.Flags = tier.flags | extraFlag;
                    HRESULT hr = factory->CreateSwapChainForHwnd(queue, win, &sd, nullptr, nullptr,
                        &out.swapChain);
                    if (SUCCEEDED(hr)) {
                        out.allowTearing = (tier.flags & DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING) != 0;
                        out.waitableObject = extraFlag != 0;
                        std::fprintf(stderr, "[dx12] swapchain OK (tier=%s waitable=%d pass=%d)\n",
                            tier.label, (int)out.waitableObject, pass);
                        break;
                    }
                    lastHr = hr;
                    std::fprintf(stderr, "[dx12] swapchain tier %s (waitable=%d) failed hr=%08X (pass=%d)\n",
                        tier.label, (int)(extraFlag != 0), (unsigned)hr, pass);
                }
            }
        }
    } else {
        dbgLog("createSwapChainForWindow: composition surface -> recreate composition directly");
    }

    if (out.swapChain) return true;

    // DirectComposition 回退
    if (win == nullptr) {
        err = "swapchain creation failed: HWND invalid, cannot use composition fallback";
        return false;
    }
    ComPtr<IDXGIFactory2> factory2;
    if (FAILED(factory->QueryInterface(IID_PPV_ARGS(&factory2)))) {
        err = "swapchain creation failed (HWND tiers) and factory lacks IDXGIFactory2";
        return false;
    }

    std::string cErr;
    if (reuse && reuse->composition) {
        out.dcompDevice = reuse->dcompDevice;
        out.dcompTarget = reuse->dcompTarget;
        out.dcompVisual = reuse->dcompVisual;
        setCompositionContent(out.dcompVisual.Get(), out.dcompDevice.Get(), nullptr, cErr);
    } else if (!initComposition(win, out, cErr)) {
        err = "swapchain HWND tiers failed; composition fallback failed: " + cErr;
        return false;
    }
    if (!createCompositionSwapChain(factory2.Get(), queue, width, height, out, cErr)) {
        err = "swapchain HWND tiers failed; composition fallback failed: " + cErr;
        return false;
    }
    std::fprintf(stderr, "[dx12] composition swapchain OK (%ux%u)\n", width, height);
    return true;
}

}  // namespace dx12mc
