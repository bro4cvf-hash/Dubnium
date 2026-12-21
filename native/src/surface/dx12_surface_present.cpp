#include "dx12_surface_internal.h"
#include "dx12_reflex.h"

#include <atomic>
#include <cstdio>
#include <cstdlib>

namespace dx12mc {

namespace {

// 实际上屏帧计数（真实帧 + 帧生成插值帧）；由 presentSurfaceInternal 在
// Present 成功后递增，供 Java 侧 F3 / Sodium 计算包含生成帧的帧率。
std::atomic<uint64_t> gPresentedFramesTotal{0};
std::atomic<uint64_t> gPresentedFramesGenerated{0};

bool acquireSurfaceImpl(Dx12Surface* s, bool waitPresents, std::string& err) {
    if (!s || !s->swapChain) {
        err = "surface not created";
        return false;
    }
    if (gRenderRunning.load(std::memory_order_acquire)) {
        static const bool sMainMmcss = []() {
            const char* env = std::getenv("DX12_MAIN_THREAD_MMCSS");
            if (!env || !*env) return true;  // default ON
            return env[0] != '0';
        }();
        if (sMainMmcss) {
            thread_local bool sBoosted = false;
            if (!sBoosted) {
                sBoosted = true;
                boostCurrentThreadMmcss("main");
            }
        }
    }
    // P48（多帧飞行）：Present 尚未完成时 GetCurrentBackBufferIndex 不会轮转，会返回
    // 上一帧已 Present 的同一个 back buffer（两帧写同一处 → 闪帧/撕裂）。真实 acquire
    // 已推迟到 blit 之前（Java Dx12GpuSurface.ensureAcquired），此时本帧录制已完成，
    // 上一帧 Present 通常早已结束 → 通常 0ms。同步/SYNC 路径（渲染线程未运行）下
    // waitForPendingPresents 内部直接返回，无额外开销。
    const bool singleOwnerLive =
        waitPresents && gRenderRunning.load(std::memory_order_acquire);
    int cachedIdx = -1;
    if (waitPresents) {
        // Phase 4A / Step 3B: default to 1 present in flight on same-adapter/desktop GPUs
        // (RTX 5060 invariant), and auto-default to 3 on MUXless hybrid dGPUs (0 DXGI outputs).
        // Override via DX12_MAX_PRESENT_INFLIGHT (e.g. 0, 1, 2, 3, 4).
        static const UINT sMaxPresentInFlight = []() -> UINT {
            const char* env = std::getenv("DX12_MAX_PRESENT_INFLIGHT");
            if (env && *env) {
                int v = std::atoi(env);
                return (v >= 0) ? static_cast<UINT>(v) : 1u;
            }
            return deviceContextForJni().isHybridAdapter ? 3u : 1u;
        }();
        // Avoid redundant double-gate: when sMaxPresentInFlight == 0,
        // waitForPendingPresentsBounded(0) already strictly gates on Present completion
        // using a lock-free fast-path + spin; only wait on the DXGI waitable object
        // when multi-frame present-in-flight pacing is explicitly enabled.
        syncWaitableFrameLatency(s);
        if (singleOwnerLive) {
            if (sMaxPresentInFlight <= 1u) {
                cachedIdx = s->cachedNextBackBufferIndex.exchange(-1, std::memory_order_acq_rel);
                if (cachedIdx < 0) {
                    waitForPendingPresentsBounded(0);
                    cachedIdx = s->cachedNextBackBufferIndex.exchange(-1, std::memory_order_acq_rel);
                }
            } else {
                // True MPI > 1 pipelining: predict next backbuffer index modulo kSurfaceBufferCount
                // so main thread doesn't collapse to waitForPendingPresentsBounded(0) while the
                // previous frame's cross-adapter Present() is still executing on DX12 Render.
                if (s->bbIndexMismatch.load(std::memory_order_acquire)) {
                    waitForPendingPresentsBounded(0);
                    s->bbIndexMismatch.store(false, std::memory_order_release);
                    const int resyncIdx = s->cachedNextBackBufferIndex.load(std::memory_order_acquire);
                    s->predictedBbIdx.store(resyncIdx >= 0 ? resyncIdx : static_cast<int>(s->swapChain->GetCurrentBackBufferIndex()),
                        std::memory_order_release);
                }
                waitForPendingPresentsBounded(sMaxPresentInFlight);
                const int bbCountLocal = static_cast<int>(s->backBuffers.size());
                int pred = s->predictedBbIdx.load(std::memory_order_relaxed);
                if (bbCountLocal > 0 && pred >= 0 && pred < bbCountLocal) {
                    cachedIdx = pred;
                    s->predictedBbIdx.store((pred + 1) % bbCountLocal, std::memory_order_release);
                } else {
                    waitForPendingPresentsBounded(0);
                    cachedIdx = s->cachedNextBackBufferIndex.exchange(-1, std::memory_order_acq_rel);
                    if (cachedIdx >= 0 && bbCountLocal > 0) {
                        s->predictedBbIdx.store((cachedIdx + 1) % bbCountLocal, std::memory_order_release);
                    }
                }
            }
        } else {
            if (gRenderRunning.load(std::memory_order_acquire) &&
                sMaxPresentInFlight > 0 &&
                s->waitableObjectEnabled && s->frameLatencyWaitableObject) {
                WaitForSingleObjectEx(s->frameLatencyWaitableObject, 100, FALSE);
            }
            waitForPendingPresentsBounded(sMaxPresentInFlight);
        }
    }
    // 以下两条为逐帧诊断（原为 dbgLog，每帧 2 次 stderr+文件 flush，实测 ~0.1-0.2ms/条，
    // 属帧关键路径纯开销）→ 降为 DEBUG，需 DX12_LOG_VERBOSE=1 才输出。
    dbgLogDebug("acquireSurface: enter surface=%p", (void*)s);
    // Single-owner DXGI access: when DX12 Render owns Present (async renderer active),
    // consume the index cached right after Present() returned instead of calling
    // GetCurrentBackBufferIndex() from the main thread.
    // Single-thread callers (e.g. dx12_bench.exe) and frame-gen (owner thread) read
    // GetCurrentBackBufferIndex() directly.
    UINT rawIdx = 0;
    if (singleOwnerLive) {
        rawIdx = (cachedIdx >= 0) ? static_cast<UINT>(cachedIdx) : s->swapChain->GetCurrentBackBufferIndex();
    } else {
        rawIdx = s->swapChain->GetCurrentBackBufferIndex();
    }
    s->currentImageIndex = (int)rawIdx;
    UINT bbCount = (UINT)s->backBuffers.size();
    dbgLogDebug("acquireSurface: rawIdx=%u bbCount=%u currentImageIndex=%d",
        rawIdx, bbCount, s->currentImageIndex);
    if (s->currentImageIndex < 0 ||
        s->currentImageIndex >= (int)bbCount) {
        // P34 容错：若 backBuffers 为空说明 surface 尚未完成配置，直接返回 false
        // 让渲染线程稍后重试；若 backBuffers 已就绪但 index 异常，尝试通过
        // GetBufferCount 交叉验证 swapchain 状态。
        if (bbCount == 0) {
            err = "acquireSurface: backBuffers empty (surface not configured yet)";
        } else {
            // 交叉验证：从 swapchain desc 获取实际 buffer 数
            DXGI_SWAP_CHAIN_DESC1 sd{};
            HRESULT hr = s->swapChain->GetDesc1(&sd);
            err = "GetCurrentBackBufferIndex returned invalid index=" + std::to_string(rawIdx)
                + " bbCount=" + std::to_string(bbCount)
                + " scGetDesc_hr=" + hrText(hr) + " BufferCount=" + std::to_string(sd.BufferCount);
        }
        return false;
    }
    // P18：如果重用的是上一帧的 back buffer（上次 blit 可能还没完成），
    // 等待该 buffer 对应的 fence 完成，再允许 CPU 写入。
    // 对于 3-buffer swapchain 正常情况，GPU 早已完成，等待为 0ms。
    // 仅在 CPU 跑太快追上 GPU 时才短暂等待（比 submitCommandList 阻塞好，
    // 因为只在真正需要重用时才等，且等的是已提交的 blit 命令而非当前帧）。
    {
        const int idx = s->currentImageIndex;
        UINT64 needed = (idx >= 0 && idx < (int)kSurfaceBufferCount)
            ? s->surfaceFences[(size_t)idx].load(std::memory_order_acquire)
            : 0;
        DeviceContext& ctx = deviceContextForJni();
        if (needed > 0 && ctx.queueFence) {
            UINT64 cv = ctx.queueFence->GetCompletedValue();
            if (cv < needed) {
                dbgLogDebug("acquireSurface: wait fence idx=%d needed=%llu cv=%llu",
                    s->currentImageIndex, (unsigned long long)needed, (unsigned long long)cv);
                std::string w;
                if (!waitForQueueFenceValue(needed, 5000000000ULL, w)) {
                    err = "acquireSurface: " + w;
                    return false;
                }
            }
        }
    }
    // 同步 lastBlitIndex：当游戏直接通过 beginRenderPass 渲染到表面纹理
    //（而非走 blitSurface 路径）时，readbackSurfacePixels 需要用最新的
    // currentImageIndex 才能读到正确的 backBuffer，否则会读到上一帧 blit 的
    // 旧数据（表现为黑屏/错误内容）。
    s->lastBlitIndex = s->currentImageIndex;
    return true;
}

// immediate=true：帧生成插入的合成帧使用——必须尽快上屏，不能等垂直同步，
// 否则每个真实帧要占两个 vblank，实际帧率反而减半。
void presentSurfaceInternal(Dx12Surface* s, bool immediate, int overrideImageIndex) {
    if (!s || !s->swapChain) {
        return;
    }
    const int presentImageIndex = (overrideImageIndex >= 0) ? overrideImageIndex : s->currentImageIndex;
    // IMMEDIATE=0 -> Present(0, ALLOW_TEARING)；FIFO_RELAXED=3 -> Present(1, 0)；
    // 其余（FIFO=2 等）-> Present(1, 0)。
    //
    // P65（全屏掉帧根因）：flip model 下，**全屏**（独立翻转/独占）时 syncInterval=0
    // 但不带 DXGI_PRESENT_ALLOW_TEARING 的 Present 仍被 DXGI 同步到垂直刷新——
    // 实测 1920x1081 每帧 Present 阻塞 ~5.6ms（~150FPS），而窗口模式走 DWM 合成
    // Present 立即返回（~0.15ms）故无此问题。传入 ALLOW_TEARING 后全屏不再同步到
    // vblank（等价官方 Vulkan 的 IMMEDIATE present，实测官方全屏 1022FPS）。
    // 前提：swapchain 创建时带 ALLOW_TEARING（s->allowTearing），且 syncInterval==0。
    const bool noVsync = (immediate || s->presentMode == 0);
    const UINT syncInterval = noVsync ? 0 : 1;
    const UINT flags = (noVsync && s->allowTearing)
        ? DXGI_PRESENT_ALLOW_TEARING : 0;
    // P15 诊断：每 30 帧打印 present 摘要（含 back buffer index + 结果）
    // P3.2 诊断：每帧检查 Backbuffer 格式和尺寸是否与窗口匹配
    if (getLogLevel() >= 2 && (presentImageIndex + 1) % 30 == 0) {
        if (!s->backBuffers.empty()) {
            ID3D12Resource* bb = s->backBuffers[(size_t)(presentImageIndex >= 0 ? presentImageIndex : 0)].Get();
            if (bb) {
                D3D12_RESOURCE_DESC bbDesc = bb->GetDesc();
                dbgLogInfo("presentSurface: idx=%d sync=%u suboptimal=%d bbFmt=%d bbW=%llu bbH=%llu winW=%u winH=%u",
                    presentImageIndex, syncInterval, (int)s->suboptimal,
                    (int)bbDesc.Format, (unsigned long long)bbDesc.Width, (unsigned long long)bbDesc.Height,
                    (unsigned)s->width, (unsigned)s->height);
            }
        }
        dbgLogInfo("presentSurface: idx=%d sync=%u flags=%u tearing=%d suboptimal=%d",
            presentImageIndex, syncInterval, flags, (int)s->allowTearing, (int)s->suboptimal);
    }
    const uint64_t reflexFrameId = (!immediate)
        ? (overrideImageIndex >= 0 ? reflexSubmittedFrameId() : reflexOnCommandsReady())
        : 0;
    if (!immediate && reflexFrameId != 0) {
        reflexMarkForFrame(REFLEX_MARKER_PRESENT_START, reflexFrameId);
    }
    HRESULT hr = s->swapChain->Present(syncInterval, flags);
    if (SUCCEEDED(hr)) {
        const int actualNext = static_cast<int>(s->swapChain->GetCurrentBackBufferIndex());
        s->cachedNextBackBufferIndex.store(actualNext, std::memory_order_release);
        const int bbCountLocal = static_cast<int>(s->backBuffers.size());
        if (overrideImageIndex >= 0 && bbCountLocal > 0) {
            const int expectedNext = (presentImageIndex + 1) % bbCountLocal;
            if (actualNext != expectedNext) {
                s->bbIndexMismatch.store(true, std::memory_order_release);
            }
        }
        gPresentedFramesTotal.fetch_add(1, std::memory_order_relaxed);
        if (immediate) {
            gPresentedFramesGenerated.fetch_add(1, std::memory_order_relaxed);
        }
    } else {
        s->cachedNextBackBufferIndex.store(-1, std::memory_order_release);
    }
    if (!immediate && reflexFrameId != 0) {
        reflexMarkForFrame(REFLEX_MARKER_PRESENT_END, reflexFrameId);
    }
    // present 后 backbuffer 所有权已释放（vanilla 每帧 acquire->blit->present，
    // 若此处不重置，configureSurface 的 ResizeBuffers 会误以为仍有 acquired
    // backbuffer 而返回 DXGI_ERROR_NOT_CURRENTLY_AVAILABLE -> 画面冻结）。
    // 异步渲染线程传入 overrideImageIndex >= 0 时不触碰 s->currentImageIndex（由主线程独占）。
    if (overrideImageIndex < 0) {
        s->currentImageIndex = -1;
    }
    if (hr == DXGI_STATUS_OCCLUDED) {
        dbgLog("presentSurface: OCCLUDED (window fully occluded) -> suboptimal");
        s->suboptimal = true;
    } else if (hr == DXGI_STATUS_MODE_CHANGED) {
        dbgLog("presentSurface: MODE_CHANGED -> suboptimal");
        s->suboptimal = true;
    } else if (FAILED(hr)) {
        static std::atomic<ULONGLONG> sLastPresentFailLogMs{0};
        const ULONGLONG now = GetTickCount64();
        ULONGLONG prev = sLastPresentFailLogMs.load(std::memory_order_relaxed);
        if (now - prev >= 2000 && sLastPresentFailLogMs.compare_exchange_strong(prev, now)) {
            const std::string status = deviceStatusTextForLog();
            fprintf(stderr, "[dx12] [W11] presentSurface: FAILED hr=0x%08lX idx=%d (%s)\n",
                (unsigned long)hr, presentImageIndex, status.c_str());
            fflush(stderr);
            dbgLog("[W11] presentSurface: FAILED hr=0x%08lX idx=%d (%s) %s",
                (unsigned long)hr, presentImageIndex, hrText(hr).c_str(), status.c_str());
        }
        s->suboptimal = true;
    } else {
        // 每帧成功路径：默认级别下静默（stderr/文件写位于帧关键路径上）。
        if (getLogLevel() >= 3) dbgLogDebug("presentSurface: ok (syncInterval=%u)", syncInterval);
        if (s->suboptimal) s->suboptimal = false;  // 正常 present 清除 suboptimal 标记
    }
}

}  // namespace

bool acquireSurface(Dx12Surface* s, std::string& err) {
    return acquireSurfaceImpl(s, true, err);
}

bool acquireSurfaceForFrameGen(Dx12Surface* s, std::string& err) {
    return acquireSurfaceImpl(s, false, err);
}

// 返回当前 acquire 的 back buffer 原始 ID3D12Resource 指针。
uintptr_t getBackBufferHandle(Dx12Surface* s) {
    if (!s || s->currentImageIndex < 0 ||
        s->currentImageIndex >= (int)s->backBuffers.size()) {
        return 0ULL;
    }
    return reinterpret_cast<uintptr_t>(s->backBuffers[(size_t)s->currentImageIndex].Get());
}

// 返回当前渲染 pass 中第一个活跃颜色附件的纹理句柄（在 pass 内调用有效）。
uintptr_t getActiveColorTextureHandle(CommandContext* ctx) {
    if (!ctx || !ctx->inRenderPass || ctx->activeColorTargets.empty()) {
        return 0ULL;
    }
    return reinterpret_cast<uintptr_t>(ctx->activeColorTargets[0]->resource.Get());
}

void presentSurface(Dx12Surface* s, int overrideImageIndex) {
    presentSurfaceInternal(s, false, overrideImageIndex);
}

void presentSurfaceInterpolated(Dx12Surface* s) {
    presentSurfaceInternal(s, true, -1);
}

void getPresentedFrameStats(uint64_t& totalPresented, uint64_t& generatedPresented) {
    totalPresented = gPresentedFramesTotal.load(std::memory_order_relaxed);
    generatedPresented = gPresentedFramesGenerated.load(std::memory_order_relaxed);
}

}  // namespace dx12mc
