// dx12-mc 原生 D3D12 层（C++）
// P5 目标：DXGI swapchain（GpuSurfaceBackend 对应物）。
// 设计参考：官方 com.mojang.blaze3d.vulkan.VulkanGpuSurface。
//
// PresentMode 序数 = 官方枚举 ordinal：
//   IMMEDIATE=0, MAILBOX=1, FIFO=2, FIFO_RELAXED=3
// DXGI FLIP 模型支持 {IMMEDIATE, FIFO, FIFO_RELAXED}（MAILBOX 无直接对应）。

#include "dx12_surface_internal.h"

#include <atomic>
#include <cstdio>
#include <vector>

namespace dx12mc {

Dx12Surface* createSurface(uintptr_t hwnd, std::string& err) {
    DeviceContext& ctx = deviceContextForJni();
    if (!ctx.device || !ctx.queue) {
        err = "device not initialized (call dx12CreateDevice first)";
        return nullptr;
    }

    // P33 诊断：清空调试层消息（防止自测期间累积的旧消息干扰本次判断）
    if (ctx.infoQueue) {
        UINT64 n = ctx.infoQueue->GetNumStoredMessages();
        if (n > 0) {
            for (UINT64 i = 0; i < n; ++i) {
                SIZE_T len = 0;
                if (FAILED(ctx.infoQueue->GetMessage((UINT)i, nullptr, &len))) continue;
                std::vector<char> buf(len > 0 ? len : 1);
                D3D12_MESSAGE* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
                if (SUCCEEDED(ctx.infoQueue->GetMessage((UINT)i, msg, &len))) {
                    const char* sev = "?";
                    switch (msg->Severity) {
                        case D3D12_MESSAGE_SEVERITY_CORRUPTION: sev = "CORRUPTION"; break;
                        case D3D12_MESSAGE_SEVERITY_ERROR:    sev = "ERROR";    break;
                        case D3D12_MESSAGE_SEVERITY_WARNING:  sev = "WARNING";  break;
                        default: break;
                    }
                    std::fprintf(stderr, "[dx12] PreSwapInfoQueue[%s] %s\n",
                        sev, msg->pDescription ? msg->pDescription : "");
                }
            }
            ctx.infoQueue->ClearStoredMessages();
        }
    }
    DXGI_ADAPTER_DESC devDesc{};
    if (!ctx.adapter) {
        err = "createSurface: ctx.adapter is null";
        return nullptr;
    }
    ctx.adapter->GetDesc(&devDesc);
    std::fprintf(stderr, "[dx12] createSurface: devLuid=%08X%08X desc=%S\n",
        devDesc.AdapterLuid.LowPart, devDesc.AdapterLuid.HighPart, devDesc.Description);
    std::fflush(stderr);
    // #region debug-point A:hwnd-validation
    HWND win = nullptr;
    LONG_PTR classStyle = 0;
    if (hwnd != 0) {
        win = reinterpret_cast<HWND>(hwnd);
        DWORD wndPid = 0;
        DWORD wndTid = GetWindowThreadProcessId(win, &wndPid);
        RECT rc{};
        BOOL hasRect = GetClientRect(win, &rc);
        wchar_t className[256]{};
        GetClassNameW(win, className, 255);
        classStyle = GetClassLongPtrW(win, GCL_STYLE);
        std::fprintf(stderr,
            "[dx12] createSurface: isWindow=%d wndTid=%lu wndPid=%lu curTid=%lu curPid=%lu clientRect=%ld,%ld-%ld,%ld hasRect=%d classStyle=0x%llx CS_OWNDC=%d CS_CLASSDC=%d CS_PARENTDC=%d class=%S\n",
            IsWindow(win) ? 1 : 0,
            (unsigned long)wndTid,
            (unsigned long)wndPid,
            (unsigned long)GetCurrentThreadId(),
            (unsigned long)GetCurrentProcessId(),
            (long)rc.left, (long)rc.top, (long)rc.right, (long)rc.bottom,
            hasRect ? 1 : 0,
            (unsigned long long)classStyle,
            (classStyle & CS_OWNDC) ? 1 : 0,
            (classStyle & CS_CLASSDC) ? 1 : 0,
            (classStyle & CS_PARENTDC) ? 1 : 0,
            className);
    }
    // #endregion

    // P33：CreateSwapChainForHwnd 在部分环境下对所有 tier 返回 E_ACCESSDENIED
    // (0x80070005，见 Issue #11)。GLFW 窗口类固定带 CS_OWNDC，此处仅作信息记录；
    // 真正的兜底是 createSwapChainForWindow() 内的多 tier 重试 + Composition 回退。
    if (win != nullptr && (classStyle & CS_OWNDC) != 0) {
        std::fprintf(stderr, "[dx12] createSurface: window class has CS_OWNDC (GLFW); "
            "composition fallback available if HWND tiers are denied\n");
    }

    ComPtr<IDXGIFactory4> factory;
    // 诊断：上一次运行在「CS_OWNDC 提示」之后、configureSurface 打印之前静默中断且无任何
    // 错误输出（见 debug.log）。此处按步骤打点并 fflush，以便把中断位置精确定位到
    // 具体调用（CreateDXGIFactory1 / EnumAdapters / ctx.adapter 赋值）。
    std::fprintf(stderr, "[dx12] createSurface: step=CreateDXGIFactory1 begin\n");
    std::fflush(stderr);
    HRESULT hr = CreateDXGIFactory1(IID_PPV_ARGS(&factory));
    std::fprintf(stderr, "[dx12] createSurface: step=CreateDXGIFactory1 done hr=%08X\n",
        (unsigned)hr);
    std::fflush(stderr);
    if (FAILED(hr)) {
        err = "CreateDXGIFactory1 failed " + hrText(hr);
        return nullptr;
    }
    // 确保 factory 能访问 device 所在的 adapter（防止多 GPU 系统上 factory/adapter 不匹配）
    {
        LUID devLuid = ctx.device->GetAdapterLuid();
        for (UINT i = 0; ; ++i) {
            ComPtr<IDXGIAdapter> adj;
            if (FAILED(factory->EnumAdapters(i, &adj))) break;
            DXGI_ADAPTER_DESC desc{};
            if (SUCCEEDED(adj->GetDesc(&desc)) &&
                desc.AdapterLuid.LowPart == devLuid.LowPart &&
                desc.AdapterLuid.HighPart == devLuid.HighPart) {
                ctx.adapter = adj;
                break;
            }
        }
    }
    std::fprintf(stderr, "[dx12] createSurface: step=adapter-scan done adapter=%p\n",
        (void*)ctx.adapter.Get());
    std::fflush(stderr);

    // P3.1 诊断：打印 SwapChain 格式，确认不是深度/单通道格式
    dbgLog("configureSurface: swapchain format=DXGI_FORMAT_R8G8B8A8_UNORM (scFmt=%d)",
        (int)DXGI_FORMAT_R8G8B8A8_UNORM);

    // P33：诊断——打印 HWND 值，帮助排查 E_ACCESSDENIED 问题。
    std::fprintf(stderr, "[dx12] dx12CreateSurface: hwnd=0x%llx queue=0x%p\n",
        (unsigned long long)hwnd, (void*)ctx.queue.Get());
    std::fflush(stderr);

    // 初始尺寸：composition 回退路径需要真实客户区尺寸；HWND 路径仍用 1x1 占位
    // （由 configureSurface 的 ResizeBuffers 调整到目标尺寸）。
    UINT initW = 1, initH = 1;
    if (win != nullptr) {
        RECT crc{};
        if (GetClientRect(win, &crc) && crc.right > crc.left && crc.bottom > crc.top) {
            initW = (UINT)(crc.right - crc.left);
            initH = (UINT)(crc.bottom - crc.top);
        }
    }

    // P33：CreateSwapChainForHwnd 在部分环境（Issue #11：NVIDIA 独显 + Intel 核显
    // 笔记本，所有 tier 返回 E_ACCESSDENIED 0x80070005）会被拒绝。先多 tier + 重试，
    // 仍失败则回退 CreateSwapChainForComposition + DirectComposition（不绑定 HWND）。
    SwapChainBundle bundle;
    std::string scErr;
    if (!createSwapChainForWindow(factory.Get(), ctx.queue.Get(), win,
            initW, initH, nullptr, bundle, scErr)) {
        // 打印调试层消息辅助诊断
        if (ctx.infoQueue) {
            UINT64 n = ctx.infoQueue->GetNumStoredMessages();
            for (UINT64 i = 0; i < n && i < 20; ++i) {
                SIZE_T len = 0;
                if (FAILED(ctx.infoQueue->GetMessage((UINT)i, nullptr, &len))) continue;
                std::vector<char> buf(len > 0 ? len : 1);
                D3D12_MESSAGE* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
                if (SUCCEEDED(ctx.infoQueue->GetMessage((UINT)i, msg, &len))) {
                    std::fprintf(stderr, "[dx12] InfoQueue[%u] %s\n",
                        (unsigned)i, msg->pDescription ? msg->pDescription : "");
                }
            }
            ctx.infoQueue->ClearStoredMessages();
        }
        err = scErr;
        return nullptr;
    }
    ComPtr<IDXGISwapChain1> swapChain1 = bundle.swapChain;

    ComPtr<IDXGISwapChain3> swapChain3;
    if (FAILED(swapChain1.As(&swapChain3))) {
        err = "swapchain does not support IDXGISwapChain3";
        return nullptr;
    }

    Dx12Surface* s = new Dx12Surface();
    s->hwnd = hwnd;
    s->swapChain = swapChain3;
    s->compositionMode = bundle.composition;
    s->dcompDevice = bundle.dcompDevice;
    s->dcompTarget = bundle.dcompTarget;
    s->dcompVisual = bundle.dcompVisual;
    // P65：记录实际创建是否带 ALLOW_TEARING（composition swapchain 不支持 tearing）。
    s->allowTearing = bundle.allowTearing;
    s->waitableObjectEnabled = bundle.waitableObject;
    initWaitableObject(s);
    // 注意：不在此处 setActiveSurface！surface 必须在 configureSurface 完成后
    // 才设为 active，否则渲染线程会在 backBuffers 为空时尝试 acquire 导致无限循环。
    return s;
}

std::vector<int> surfacePresentModes() {
    // IMMEDIATE=0, FIFO=2, FIFO_RELAXED=3（MAILBOX=1 在 DXGI FLIP 下无直接对应）
    return {0, 2, 3};
}

void destroySurface(Dx12Surface* s) {
    if (!s) return;
    dbgLog("destroySurface: enter surface=%p", (void*)s);
    // P33 修复：async render thread 可能在 destroySurface 期间仍在操作同一 swapchain。
    // 先等待渲染线程完成当前帧（仅同步，不销毁线程），再等 GPU 空闲，
    // 避免 deviceWaitIdle → queue->Signal 与渲染线程的 Present 并发访问 swapchain 导致崩溃。
    waitForRenderThreadSubmit();
    std::string err;
    deviceWaitIdle(err);
    // P33 fix：等待 per-surface present fence，确保 Display Controller 已完成
    // flip 并释放 backbuffer 引用。IMMEDIATE 模式 + FLIP_DISCARD 下，deviceWaitIdle
    // 不等待 display controller，backbuffer 仍可能被 DWM 异步读取。
    {
        UINT64 pv = 0;
        for (UINT i = 0; i < kSurfaceBufferCount; ++i) {
            UINT64 v = s->surfacePresentFences[i].load(std::memory_order_acquire);
            if (v > pv) pv = v;
        }
        if (pv > 0) {
            DeviceContext& dc = deviceContextForJni();
            if (dc.queueFence) {
                HANDLE hEvt = CreateEventW(nullptr, FALSE, FALSE, nullptr);
                if (hEvt) {
                    HRESULT hr = dc.queueFence->SetEventOnCompletion(pv, hEvt);
                    if (SUCCEEDED(hr)) {
                        WaitForSingleObject(hEvt, 5000);
                    }
                    CloseHandle(hEvt);
                }
            }
        }
    }
    // P33 fix：present fence 等 GPU 完成所有命令（含 present），此时再 flush
    // 延迟删除对象，确保不在 GPU 仍引用资源时释放它们（消除 PreSwapInfoQueue
    // CORRUPTION 警告的根本原因）。
    flushPendingDeletes();
    closeWaitableObject(s);
    if (getActiveSurface() == s) setActiveSurface(nullptr);
    delete s;
    dbgLog("destroySurface: done surface=%p", (void*)s);
}

// 仅清理表面，不调用 deviceWaitIdle（供 C++ 内部使用：render thread 已自行退出后调用）
void destroySurfaceNoWaitIdle(Dx12Surface* s) {
    if (!s) return;
    closeWaitableObject(s);
    if (getActiveSurface() == s) setActiveSurface(nullptr);
    delete s;
}

}  // namespace dx12mc
