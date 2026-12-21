#include "dx12_surface_internal.h"

#include <chrono>
#include <thread>

namespace dx12mc {

bool configureSurface(Dx12Surface* s, int width, int height, int presentMode,
    std::string& err) {
    DeviceContext& ctx = deviceContextForJni();
    if (!s || !s->swapChain) {
        err = "surface not created";
        return false;
    }
    // 窗口最小化/边框切换瞬间 WM_SIZE 可能传 0 尺寸——ResizeBuffers 对 0 尺寸
    // 返回 DXGI_ERROR_INVALID_CALL (0x887A0001)，保持旧尺寸继续，不视为错误。
    // 非 0 尺寸时也偶发 INVALID_CALL（DWM 仍持有 backbuffer 引用，与 NOT_CURRENTLY_AVAILABLE
    // 同源竞态），交由下方重试循环处理。
    if (width <= 0 || height <= 0) {
        s->presentMode = presentMode;
        return true;
    }
    // 防御：glfwGetFramebufferSize 在某些时机（DWM 切换/显示器热插拔瞬间）会返回错误
    // 尺寸（如 854x1048 而非实际的 854x480）。若新高度相对旧高度偏差超过 2 倍且宽度
    // 未变化，视为无效回调，保留旧尺寸避免 swapchain 重建为错误比例导致黑屏。
    if (s->width > 0 && s->height > 0
        && width == s->width && height > static_cast<int>(s->height) * 2) {
        dbgLog("configureSurface: rejecting invalid height %d (current %d), keeping old",
            height, s->height);
        s->presentMode = presentMode;
        return true;
    }
    s->presentMode = presentMode;

    // 新尺寸与当前 swapchain 一致时，无需 ResizeBuffers（避免已重建的 swapchain
    // 被错误尺寸锁死后再调 ResizeBuffers 仍报 INVALID_CALL）。
    if ((UINT)width == s->width && (UINT)height == s->height) {
        dbgLog("configureSurface: size unchanged %dx%d, skip ResizeBuffers", width, height);
        return true;
    }

    // Drain any in-flight render-thread submit/present BEFORE deviceWaitIdle() + ResizeBuffers
    // so resizing never races with an in-flight render-thread Present().
    waitForRenderThreadSubmit();
    waitForPendingPresents();

    // ResizeBuffers 前必须等 GPU 完全空闲：FLIP model 下 backbuffer 仍被
    // 上一帧命令队列引用时，ResizeBuffers 返回 DXGI_ERROR_NOT_CURRENTLY_AVAILABLE
    // (0x887A0001)——游戏启动/窗口调整时多次 configure 失败即此原因。
    // deviceWaitIdle 现已确保等待一个绝对高于 GPU 已完成值的 fence，
    // 避免提前返回导致 DWM 仍持有 backbuffer 引用而失败（DXGI_ERROR_INVALID_CALL）。
    // 镜像官方 VulkanGpuSurface 调整 swapchain 前的 waitIdle 语义。
    if (!deviceWaitIdle(err)) {
        err = "deviceWaitIdle before ResizeBuffers failed: " + err;
        return false;
    }
    dbgLog("configureSurface: idle ok, ResizeBuffers %dx%d mode=%d", width, height, presentMode);
    // 防御：vanilla 在 acquire 与 present 之间若被窗口事件触发 configure，
    // 会残留"已 acquire 未 present"的 backbuffer；ResizeBuffers 对其返回
    // DXGI_ERROR_NOT_CURRENTLY_AVAILABLE -> MC surfaceIsInvalid=true -> 之后
    // 不再 acquire/blit/present -> 画面冻结（渲染仍继续）。先 Present 释放。
    if (s->currentImageIndex >= 0) {
        dbgLog("configureSurface: releasing acquired backbuffer idx=%d before ResizeBuffers",
            s->currentImageIndex);
        s->swapChain->Present(0, s->allowTearing ? DXGI_PRESENT_ALLOW_TEARING : 0);
        s->currentImageIndex = -1;
    }
    s->pendingPresentIndex.store(-1, std::memory_order_release);
    s->cachedNextBackBufferIndex.store(-1, std::memory_order_release);
    // composition 模式：DirectComposition 持有 backbuffer 引用，ResizeBuffers /
    // 释放 swapchain 前必须先解绑 visual 内容并 Commit，否则报 INVALID_CALL。
    if (s->compositionMode) {
        std::string uErr;
        if (!setCompositionContent(s->dcompVisual.Get(), s->dcompDevice.Get(), nullptr, uErr)) {
            dbgLog("configureSurface: unbind composition content failed: %s", uErr.c_str());
        }
    }
    // 使用 swap chain 创建时的格式，而非 s->format（后者可能因内存损坏/误用而变为无效值，
    // 导致 ResizeBuffers 以 0x887A0001 (DXGI_ERROR_INVALID_CALL) 失败）。
    const DXGI_FORMAT scFmt = DXGI_FORMAT_R8G8B8A8_UNORM;
    // Match creation flags: ResizeBuffers requires the same tearing/waitable flags.
    const UINT scFlags = s->compositionMode ? 0 :
        ((s->allowTearing ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING : 0) |
         (s->waitableObjectEnabled ? DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT : 0));
    // D3D12 flip-model 硬性要求：ResizeBuffers 前必须释放对旧 back buffer 的所有引用，
    // 否则返回 DXGI_ERROR_INVALID_CALL，且重试永远不会成功（DWM 竞争与引用计数无关）。
    // 之前此处保留了 backBuffers 的 ComPtr 与 rtvHandles，导致窗口第一次放大时
    // ResizeBuffers 必然失败 → 走重建分支 → 重建出的 swapchain 是 1x1 占位尺寸 →
    // 画面被拉伸成一片纯灰色，且之后尺寸被记为放大后尺寸而永不修复。
    // Preserve s->rtvHandles across ResizeBuffers/recreate so RTV heap slots are reused.
    s->backBuffers.clear();
    HRESULT hr = S_OK;
    // deviceWaitIdle 完成后 DWM 合成器可能仍在异步持有 backbuffer 引用（flip model
    // + 窗口/全屏切换时常见竞态）。多次重试 + 递增等待，最多等 ~1s。
    for (int retry = 0; retry < 10; ++retry) {
        if (retry > 0) {
            int waitMs = (1 << retry);  // 2,4,8,16,32,64,128,256,512 ms
            dbgLog("configureSurface: retry %d after %dms", retry, waitMs);
            std::this_thread::sleep_for(std::chrono::milliseconds(waitMs));
        }
        hr = s->swapChain->ResizeBuffers(kSurfaceBufferCount, (UINT)width, (UINT)height,
            scFmt, scFlags);
        if (SUCCEEDED(hr)) {
            dbgLog("configureSurface: ResizeBuffers ok (retry=%d)", retry);
            break;
        }
        dbgLog("configureSurface: ResizeBuffers failed %s (retry=%d)", hrText(hr).c_str(), retry);
        // INVALID_CALL 与 NOT_CURRENTLY_AVAILABLE 同源：DWM 异步持有 backbuffer 引用时
        // 均可能出现，统一重试（递增等待，最多 ~1s）。
        if (hr != DXGI_ERROR_NOT_CURRENTLY_AVAILABLE && hr != DXGI_ERROR_INVALID_CALL) break;
    }
    if (FAILED(hr)) {
        // ResizeBuffers 全部失败（flip model 限制）：参照 VulkanGpuSurface.configure()
        // 的做法——销毁旧 swapchain 后重建全新 swapchain（同样尺寸、同样 HWND）。
        // 必须先 Release 旧 swapchain，否则 CreateSwapChainForHwnd 返回 E_ACCESSDENIED。
        dbgLog("configureSurface: ResizeBuffers FAILED after 10 retries, falling back to recreate");
        // 先 Present 释放任何残留的 acquired backbuffer
        if (s->currentImageIndex >= 0) {
            s->swapChain->Present(0, s->allowTearing ? DXGI_PRESENT_ALLOW_TEARING : 0);
            s->currentImageIndex = -1;
        }
        deviceWaitIdle(err);
        closeWaitableObject(s);
        s->swapChain.Reset();
        s->backBuffers.clear();
        s->currentImageIndex = -1;
        s->pendingPresentIndex.store(-1, std::memory_order_release);
        s->cachedNextBackBufferIndex.store(-1, std::memory_order_release);
        s->lastBlitIndex = -1;

        // 重建 swapchain（与 createSurface 相同的策略：HWND 多 tier + 重试，
        // 全部被拒则回退 composition）。
        ComPtr<IDXGIFactory4> factory;
        hr = CreateDXGIFactory1(IID_PPV_ARGS(&factory));
        if (FAILED(hr)) {
            err = "CreateDXGIFactory1 failed " + hrText(hr);
            return false;
        }
        // 已是 composition 模式时复用现有 composition 对象（对同一 HWND 重复
        // CreateTargetForHwnd 会返回 WINDOW_ALREADY_COMPOSED），直接重建 swapchain。
        SwapChainBundle reuse;
        if (s->compositionMode) {
            reuse.composition = true;
            reuse.dcompDevice = s->dcompDevice;
            reuse.dcompTarget = s->dcompTarget;
            reuse.dcompVisual = s->dcompVisual;
        }
        SwapChainBundle bundle;
        std::string rErr;
        if (!createSwapChainForWindow(factory.Get(), ctx.queue.Get(),
                reinterpret_cast<HWND>(s->hwnd), (UINT)width, (UINT)height,
                s->compositionMode ? &reuse : nullptr, bundle, rErr)) {
            err = rErr + " (recreate)";
            return false;
        }
        if (FAILED(bundle.swapChain.As(&s->swapChain))) {
            err = "swapchain does not support IDXGISwapChain3";
            return false;
        }
        s->compositionMode = bundle.composition;
        s->dcompDevice = bundle.dcompDevice;
        s->dcompTarget = bundle.dcompTarget;
        s->dcompVisual = bundle.dcompVisual;
        s->allowTearing = bundle.allowTearing;
        s->waitableObjectEnabled = bundle.waitableObject;
        initWaitableObject(s);
        dbgLog("configureSurface: recreated swapchain %dx%d (composition=%d waitable=%d)",
            width, height, (int)s->compositionMode, (int)s->waitableObjectEnabled);
    }

    // composition 模式：把 visual 内容重新绑回（ResizeBuffers 后的同一 swapchain，
    // 或重建后的新 swapchain）。
    if (s->compositionMode) {
        std::string bErr;
        if (!setCompositionContent(s->dcompVisual.Get(), s->dcompDevice.Get(),
                s->swapChain.Get(), bErr)) {
            err = "configureSurface: rebind composition content failed: " + bErr;
            return false;
        }
    }

    // 仅在成功路径上更新尺寸：失败时保持旧尺寸，避免后续调用因 s->width/s->height
    // 已被设为错误值而反复尝试无效 ResizeBuffers。
    s->width = (UINT)width;
    s->height = (UINT)height;

    // 重新取 back buffers + RTV（复用已有 rtvHandles 槽位，防止 resize 泄漏 RTV 堆）
    s->backBuffers.resize(kSurfaceBufferCount);
    if (s->rtvHandles.size() < kSurfaceBufferCount) {
        s->rtvHandles.resize(kSurfaceBufferCount, D3D12_CPU_DESCRIPTOR_HANDLE{});
    }
    for (auto& f : s->surfaceFences) {
        f.store(0, std::memory_order_release);  // P18：per-backbuffer fence 初值
    }
    for (UINT i = 0; i < kSurfaceBufferCount; ++i) {
        hr = s->swapChain->GetBuffer(i, IID_PPV_ARGS(&s->backBuffers[i]));
        if (FAILED(hr)) {
            err = "GetBuffer failed " + hrText(hr);
            return false;
        }
        D3D12_CPU_DESCRIPTOR_HANDLE rtv = s->rtvHandles[i];
        if (rtv.ptr == 0) {
            rtv = allocRtvHandle(err);
            if (rtv.ptr == 0) {
                return false;
            }
            s->rtvHandles[i] = rtv;
        }
        ctx.device->CreateRenderTargetView(s->backBuffers[i].Get(), nullptr, rtv);
    }
    if (s->backBuffers[0]) {
        const D3D12_RESOURCE_DESC bbDesc = s->backBuffers[0]->GetDesc();
        s->bbFormat = bbDesc.Format;
        s->bbMipLevels = bbDesc.MipLevels;
        s->bbSampleCount = static_cast<UINT16>(bbDesc.SampleDesc.Count);
    }
    // Initialize single-owner backbuffer index cache while render thread & present are drained.
    const int initBbIdx = static_cast<int>(s->swapChain->GetCurrentBackBufferIndex());
    s->cachedNextBackBufferIndex.store(initBbIdx, std::memory_order_release);
    s->predictedBbIdx.store(initBbIdx, std::memory_order_release);
    s->bbIndexMismatch.store(false, std::memory_order_release);
    // P35：配置完成后才设为 active surface，确保渲染线程不会在 backBuffers 未就绪时 acquire。
    setActiveSurface(s);
    dbgLogInfo("configureSurface: registered active surface=%p bbCount=%u", (void*)s,
        (UINT)s->backBuffers.size());
    return true;
}

}  // namespace dx12mc
