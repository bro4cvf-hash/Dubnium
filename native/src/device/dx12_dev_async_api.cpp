#include "dx12_device_internal.h"

namespace dx12mc {
using namespace dev;

bool initAsyncRenderer(UINT workerCount) {
    (void)workerCount;
    std::string initErr;
    if (!ensureDevice(initErr)) return false;
    if (gRenderRunning) return true;

    gSpscRing.reset();
    gSpscRing.evtWork  = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    gSpscRing.evtSpace = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!gSpscRing.evtWork || !gSpscRing.evtSpace) {
        dbgLog("initAsyncRenderer(spsc): CreateEvent failed");
        if (gSpscRing.evtWork)  { CloseHandle(gSpscRing.evtWork);  gSpscRing.evtWork = nullptr; }
        if (gSpscRing.evtSpace) { CloseHandle(gSpscRing.evtSpace); gSpscRing.evtSpace = nullptr; }
        return false;
    }

    gAsyncRenderCtx = nullptr;
    {
        std::lock_guard<std::mutex> lk(gPresentMtx);
        gSubmittedFrames = 0;
        gPresentedFrames = 0;
        gSubmittedFramesAtomic.store(0, std::memory_order_release);
        gPresentedFramesAtomic.store(0, std::memory_order_release);
    }
    gRenderRunning = true;
    gRenderThread = std::thread([]() {
        DWORD ret = renderThreadFunc(nullptr);
        (void)ret;
    });

    dbgLogInfo("initAsyncRenderer: started render thread (mode=spsc)");
    return true;
}

void destroyAsyncRenderer() {
    if (!gRenderRunning) return;

    if (gRenderThread.joinable()) {
        SubmitEntry shut{};
        shut.kind = SubmitKind::Shutdown;
        gSpscRing.push(shut, 1000);
        gRenderRunning.store(false, std::memory_order_release);
        if (gSpscRing.evtWork)  SetEvent(gSpscRing.evtWork);
        if (gSpscRing.evtSpace) SetEvent(gSpscRing.evtSpace);
        gRenderThread.join();
    } else {
        gRenderRunning = false;
    }

    if (gSpscRing.evtWork)  { CloseHandle(gSpscRing.evtWork);  gSpscRing.evtWork = nullptr; }
    if (gSpscRing.evtSpace) { CloseHandle(gSpscRing.evtSpace); gSpscRing.evtSpace = nullptr; }
    gSpscRing.reset();
    gAsyncRenderCtx = nullptr;
    dbgLogInfo("destroyAsyncRenderer: done");
}

bool asyncRenderBeginFrame(CommandContext* ctx, std::string& err) {
    if (!gRenderRunning) {
        gAsyncOwnsPresent = false;
        err = "asyncRenderBeginFrame: renderer not running";
        return false;
    }
    if (getActiveSurface() == nullptr) {
        dbgLogInfo("asyncRenderBeginFrame: no active surface, fallback sync");
        gAsyncOwnsPresent = false;
        return false;
    }
    gAsyncOwnsPresent.store(false, std::memory_order_release);
    gAsyncRenderCtx.store(ctx, std::memory_order_release);
    return true;
}

bool asyncRenderWaitComplete(CommandContext* ctx, UINT64 timeoutMs, std::string& err) {
    (void)ctx;
    if (!gRenderRunning.load(std::memory_order_acquire)) return false;
    const uint64_t target = gSpscRing.lastEnqueuedSeq.load(std::memory_order_acquire);
    if (gSpscRing.waitForSeq(gSpscRing.submittedSeq, target, timeoutMs, kAsyncEventSpinBudgetUs)) {
        gAsyncRenderCtx.store(nullptr, std::memory_order_release);
        return true;
    }
    err = "asyncRenderWaitComplete(spsc): timeout";
    dbgLogInfo("asyncRenderWaitComplete(spsc): TIMEOUT target=%llu submitted=%llu",
        (unsigned long long)target,
        (unsigned long long)gSpscRing.submittedSeq.load(std::memory_order_relaxed));
    return false;
}

bool asyncRenderIsRecordingReady(CommandContext* ctx) {
    (void)ctx;
    return gRenderRunning.load(std::memory_order_acquire);
}

bool asyncRenderWaitRecordingReady(CommandContext* ctx, UINT64 timeoutMs) {
    (void)ctx;
    (void)timeoutMs;
    return gRenderRunning.load(std::memory_order_acquire);
}

bool isListOpen(CommandContext* ctx) {
    return ctx && ctx->listOpen;
}

UINT currentDrawFrameSlot(CommandContext* ctx) {
    if (!ctx) return 0;
    return (UINT)(ctx->fenceValue % kDrawHeapSections);
}

UINT asyncDrawHeapSize() {
    return kDrawHeapPerFrame * kDrawHeapSections;
}

void asyncSendCommandsReady(CommandContext* ctx) {
    if (!gRenderRunning) return;
    reflexOnCommandsReady();
    Dx12Surface* s = getActiveSurface();
    int bbIdx = -1;
    if (s) {
        bbIdx = s->currentImageIndex;
        s->pendingPresentIndex.store(-1, std::memory_order_release);
        s->currentImageIndex = -1;
    }
    SubmitEntry entry{};
    entry.kind = SubmitKind::Frame;
    entry.ctx = ctx;
    entry.surface = s;
    entry.listSlot = ctx ? ctx->currentListSlot : 0;
    entry.backBufferIdx = bbIdx;
    if (ctx && ctx->listOpen) {
        std::string closeErr;
        if (endCommandList(ctx, closeErr)) {
            entry.hasClosedList = true;
        } else {
            dbgLog("asyncSendCommandsReady(spsc): endCommandList FAILED: %s", closeErr.c_str());
            entry.hasClosedList = false;
        }
    }
    if (!gSpscRing.push(entry, 5000)) {
        dbgLog("asyncSendCommandsReady(spsc): ring push FAILED");
        if (s && bbIdx >= 0) {
            s->cachedNextBackBufferIndex.store(bbIdx, std::memory_order_release);
        }
    }
}

void clearAsyncRenderCtx() {
    gAsyncRenderCtx = nullptr;
}

void boostCurrentThreadMmcss(const char* role) {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_ABOVE_NORMAL);
    thread_local MmcssGuard tMmcssGuard;
    dbgLogInfo("boostCurrentThreadMmcss: role=%s tid=%lu mmcss=%d",
        role ? role : "unknown",
        (unsigned long)GetCurrentThreadId(),
        tMmcssGuard.handle ? 1 : 0);
}

D3D12_CPU_DESCRIPTOR_HANDLE drawHeapCpuAt(UINT absSlot) {
    D3D12_CPU_DESCRIPTOR_HANDLE h = gCtx.drawHeapCpuStart;
    if (h.ptr != 0 && absSlot < gCtx.drawHeapCapacity) {
        h.ptr += static_cast<SIZE_T>(absSlot) * static_cast<SIZE_T>(gCtx.drawInc);
    }
    return h;
}

D3D12_GPU_DESCRIPTOR_HANDLE drawHeapGpuAt(UINT absSlot) {
    D3D12_GPU_DESCRIPTOR_HANDLE h = gCtx.drawHeapGpuStart;
    if (h.ptr != 0 && absSlot < gCtx.drawHeapCapacity) {
        h.ptr += static_cast<UINT64>(absSlot) * static_cast<UINT64>(gCtx.drawInc);
    }
    return h;
}

bool ensureDrawHeapBound(CommandContext* ctx) {
    if (!ctx || !ctx->commandList || !gCtx.drawHeap) return false;
    if (ctx->drawHeapBound) return true;
    ID3D12DescriptorHeap* heaps[] = { gCtx.drawHeap.Get() };
    ctx->commandList->SetDescriptorHeaps(1, heaps);
    ctx->drawHeapBound = true;
    return true;
}

std::string deviceStatusTextForLog() {
    return deviceStatusText();
}

}  // namespace dx12mc
