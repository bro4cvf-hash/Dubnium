#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

CommandContext* createCommandEncoderWithRing(UINT ringSlots, std::string& err) {
    if (!ensureDevice(err)) return nullptr;
    DBG_LOG_DEBUG("createCommandEncoder: enter");
    if (ringSlots < 1) ringSlots = 1;
    if (ringSlots > kMaxCommandRing) ringSlots = kMaxCommandRing;
    auto ctx = std::make_unique<CommandContext>();
    ctx->ringSize = ringSlots;
    for (UINT i = 0; i < ringSlots; ++i) {
        if (FAILED(gCtx.device->CreateCommandAllocator(
                D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&ctx->allocators[i])))) {
            err = "createCommandEncoder: CreateCommandAllocator failed"; return nullptr;
        }
    }
    // P55：创建 ringSlots 条 command list，与 allocator 一一对应（多帧飞行）。
    for (UINT i = 0; i < ringSlots; ++i) {
        if (FAILED(gCtx.device->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT,
                ctx->allocators[i].Get(), nullptr, IID_PPV_ARGS(&ctx->commandLists[i])))) {
            err = "createCommandEncoder: CreateCommandList failed"; return nullptr;
        }
        // 初始 closed 状态；beginCommandList 时 Reset。
        ctx->commandLists[i]->Close();
        if (FAILED(ctx->commandLists[i].As(&ctx->commandLists6[i]))) {
            ctx->commandLists6[i].Reset();
        }
    }
    ctx->currentListSlot = 0;
    ctx->commandList = ctx->commandLists[0].Get();
    ctx->commandList6 = ctx->commandLists6[0].Get();
    if (FAILED(gCtx.device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&ctx->fence)))) {
        err = "createCommandEncoder: CreateFence failed"; return nullptr;
    }
    ctx->fenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!ctx->fenceEvent) { err = "createCommandEncoder: CreateEvent failed"; return nullptr; }
    dbgLogInfo("createCommandEncoder: done ctx=%p ring=%u", (void*)ctx.get(), ringSlots);
    return ctx.release();
}

CommandContext* createCommandEncoder(std::string& err) {
    return createCommandEncoderWithRing(kCommandRingSize, err);
}

void destroyCommandEncoder(CommandContext* ctx) {
    if (!ctx) return;
    clearLazyPassState(ctx);
    DBG_LOG_DEBUG("destroyCommandEncoder: enter fenceValue=%llu", (unsigned long long)ctx->fenceValue);
    // 该 ctx 可能仍有未执行的已提交命令（如 createBuffer(data) 的 submit 后
    // 立即 close）；先等它全部完成再销毁 allocator，否则 GPU 在使用已释放的
    // allocator 会导致 DXGI_ERROR_DEVICE_REMOVED。
    if (ctx->lastSubmitQueueFence > 0) {
        std::string err;
        if (!waitForQueueFenceValue(ctx->lastSubmitQueueFence, 5000000000ULL, err)) {
            dbgLog("destroyCommandEncoder: wait FAILED: %s", err.c_str());
        }
    }
    // 若该 ctx 仍处于打开（begin 后从未 submit）状态：命令列表即将销毁，
    // 从未进入 GPU 执行队列，引用它的资源随之不再被任何命令列表引用，
    // 因此计入的打开计数一并释放；计数归零时顺带 flush 延迟删除对象。
    if (ctx->listOpen) {
        ctx->listOpen = 0;
        int prev = gOpenListCount.load(std::memory_order_relaxed);
        while (prev > 0 && !gOpenListCount.compare_exchange_weak(
                   prev, prev - 1, std::memory_order_acq_rel, std::memory_order_relaxed)) {
        }
        dbgLog("destroyCommandEncoder: openList now=%d", gOpenListCount.load(std::memory_order_acquire));
        if (gOpenListCount.load(std::memory_order_acquire) == 0) flushPendingDeletes(/*force=*/false, /*timeBudgeted=*/true);
    }
    const UINT cleanupRing = std::min<UINT>(ctx->ringSize, kCommandRingSize);
    for (UINT i = 0; i < cleanupRing; ++i) {
        if (ctx->indirectRing[i] && ctx->indirectRingPtr[i]) {
            ctx->indirectRing[i]->Unmap(0, nullptr);
            ctx->indirectRingPtr[i] = nullptr;
        }
        ctx->indirectRing[i].Reset();
        if (ctx->indirectCbvRing[i] && ctx->indirectCbvRingPtr[i]) {
            ctx->indirectCbvRing[i]->Unmap(0, nullptr);
            ctx->indirectCbvRingPtr[i] = nullptr;
        }
        ctx->indirectCbvRing[i].Reset();
        if (ctx->scratchUploadSlab[i] && ctx->scratchUploadPtr[i]) {
            ctx->scratchUploadSlab[i]->Unmap(0, nullptr);
            ctx->scratchUploadPtr[i] = nullptr;
        }
        ctx->scratchUploadSlab[i].Reset();
        ctx->scratchUploadSize[i] = 0;
        ctx->scratchUploadCursor[i] = 0;
        ctx->scratchUploadRetired[i].clear();
        ctx->scratchReadbackSlab[i].Reset();
        ctx->scratchReadbackSize[i] = 0;
        ctx->scratchReadbackCursor[i] = 0;
    }
    if (ctx->fenceEvent) CloseHandle(ctx->fenceEvent);
    delete ctx;
    dbgLogInfo("destroyCommandEncoder: done ctx=%p", (void*)ctx);
}

bool beginCommandList(CommandContext* ctx, std::string& err) {
    if (!ctx) { err = "beginCommandList: null ctx"; return false; }
    // P33 fix：若列表已打开（构造函数或先前调用已打开），幂等返回——不再 Reset
    // 同一 allocator，避免 E_FAIL（allocator 仍在 GPU 使用中）。
    if (ctx->listOpen) {
        if (ctx->nextDrawSlot > 65536) {
            static std::atomic<ULONGLONG> sLastRunawayLogMs{0};
            const ULONGLONG now = GetTickCount64();
            ULONGLONG prev = sLastRunawayLogMs.load(std::memory_order_relaxed);
            if (now - prev >= 2000 && sLastRunawayLogMs.compare_exchange_strong(prev, now)) {
                const UINT64 qf = gCtx.queueFenceValue.load(std::memory_order_relaxed);
                fprintf(stderr, "[dx12] [W11] beginCommandList: listOpen=1 with high nextDrawSlot=%u (fenceValue=%llu, qf=%llu)\n",
                    (unsigned)ctx->nextDrawSlot,
                    (unsigned long long)ctx->fenceValue,
                    (unsigned long long)qf);
                fflush(stderr);
                dbgLog("[W11] beginCommandList: listOpen=1 with high nextDrawSlot=%u (fenceValue=%llu, qf=%llu)",
                    (unsigned)ctx->nextDrawSlot,
                    (unsigned long long)ctx->fenceValue,
                    (unsigned long long)qf);
            }
        }
        return true;
    }
    // P55（command list 三路 ring）：选一个 ring 槽位 = fenceValue % 3。
    // 此前只有单条 commandList，主线程必须等**上一帧**（fenceValue）GPU 执行完
    // 才能 Reset 同一条 list，导致 CPU 录制与 GPU 执行完全串行（实测 GPU 33%/
    // CPU 29% 却只跑到 ~680 FPS）。现在 list 与 allocator 一一对应同一槽位，
    // 录制帧 N 时用的是帧 N-3 的槽位，只需等该槽位**上一次**提交的 per-list
    // fence（slotFence[slot]）完成，即可与最近两帧的 GPU 执行重叠。
    UINT slot = (UINT)(ctx->fenceValue % (UINT64)ctx->ringSize);
    ctx->currentListSlot = slot;
    ctx->commandList = ctx->commandLists[slot].Get();
    ctx->commandList6 = ctx->commandLists6[slot].Get();
    return beginCommandListWithWait(ctx, ctx->slotQueueFence[slot], err);
}

static bool recreateCommandListSlot(CommandContext* ctx, UINT slot,
    bool poisoned, HRESULT firstResetHr, HRESULT retryHr,
    UINT64 waitForValue, std::string& err) {
    std::string drainErr;
    if (ctx->slotQueueFence[slot] > 0) {
        waitForQueueFenceValue(ctx->slotQueueFence[slot], 5'000'000'000ULL, drainErr);
    }
    ctx->commandLists[slot].Reset();
    ctx->commandLists6[slot].Reset();
    ctx->commandList = nullptr;
    ctx->commandList6 = nullptr;
    ComPtr<ID3D12CommandAllocator> newAlloc;
    const HRESULT allocHr = gCtx.device->CreateCommandAllocator(
        D3D12_COMMAND_LIST_TYPE_DIRECT, IID_PPV_ARGS(&newAlloc));
    if (SUCCEEDED(allocHr) && newAlloc) {
        ctx->allocators[slot] = std::move(newAlloc);
    }
    ComPtr<ID3D12GraphicsCommandList> replacement;
    const HRESULT createHr = gCtx.device->CreateCommandList(
        0, D3D12_COMMAND_LIST_TYPE_DIRECT,
        ctx->currentAllocator().Get(), nullptr,
        IID_PPV_ARGS(&replacement));
    if (SUCCEEDED(createHr) && replacement) {
        if (poisoned) {
            dbgLog("[dx12] Recreated poisoned cmdList slot=%d", (int)slot);
        } else {
            dbgLog("beginCommandListWithWait: recreated command list+alloc slot=%u fence=%llu (reset=%s, retry=%s, allocHr=%s)",
                (unsigned)slot,
                (unsigned long long)ctx->fenceValue,
                hrText(firstResetHr).c_str(),
                hrText(retryHr).c_str(),
                hrText(allocHr).c_str());
        }
        ctx->commandLists[slot] = std::move(replacement);
        ctx->commandList = ctx->commandLists[slot].Get();
        ctx->commandLists6[slot].Reset();
        if (FAILED(ctx->commandLists[slot].As(&ctx->commandLists6[slot]))) {
            ctx->commandLists6[slot].Reset();
        }
        ctx->commandList6 = ctx->commandLists6[slot].Get();
        return true;
    }
    err = "beginCommandListWithWait: list Reset " + hrText(firstResetHr)
        + " retry " + hrText(retryHr)
        + " recreate " + hrText(createHr)
        + " fence=" + std::to_string((unsigned long long)ctx->fenceValue)
        + " slot=" + std::to_string((unsigned)slot)
        + " wait=" + std::to_string((unsigned long long)waitForValue)
        + " openLists=" + std::to_string(gOpenListCount.load(std::memory_order_relaxed))
        + " — " + deviceStatusText();
    return false;
}

bool beginCommandListWithWait(CommandContext* ctx, UINT64 waitForValue, std::string& err) {
    if (!ctx) { err = "beginCommandListWithWait: null ctx"; return false; }
    // P6 诊断：转储上一帧累积的验证错误（Close 成功后不打印不代表无错）。
    if (getLogLevel() >= 3) dumpInfoQueueMessages();
    DBG_LOG_DEBUG("beginCommandListWithWait: fenceValue=%llu waitValue=%llu",
        (unsigned long long)ctx->fenceValue, (unsigned long long)waitForValue);
    // P33 async：若 waitForValue > 0，先等 GPU 完成对应提交后再 Reset allocator。
    // 这是对齐官方 Vulkan 双缓冲模式的关键——Vulkan 在 signalSemaphore(idx) 后
    // awaitSubmitCompletion(idx-2) 再 reset command pool，保证 GPU 不再引用。
    // D3D12 等效：Signal(fence, N) → beginCommandList 等 fence=N 完成。
    //
    // P40 fix：改用 per-command-list fence（ctx->fence）而非 queue fence。
    // queue fence 仅表示命令已入队执行，GPU 可能仍在处理；
    // per-command-list fence 在 GPU 真正执行完该命令列表后才 signal，
    // 保证 allocator 不再被 GPU 引用，Reset 不会 hang。
    // Wave 2B: wait only on per-command-list fence (ctx->fence) — queueFence is a
    // different fence domain and mixing them causes redundant/wrong waits.
    if (waitForValue > 0) {
        static const bool sBeginProf = (std::getenv("DX12_PROF") != nullptr);
        const double tWaitStart = sBeginProf ? nowMs() : 0.0;
        std::string fenceErr;
        if (!waitForQueueFenceValue(waitForValue, 5'000'000'000ULL, fenceErr)) {
            dbgLog("beginCommandListWithWait: queue fence wait FAILED: %s", fenceErr.c_str());
            return false;
        }
        if (sBeginProf) {
            gLastBeginCmdWaitMs.store(nowMs() - tWaitStart, std::memory_order_relaxed);
        }
        DBG_LOG_DEBUG("beginCommandListWithWait: queue fence wait done val=%llu",
            (unsigned long long)waitForValue);
    }
    const UINT slot = ctx->currentListSlot;
    if (slot < kMaxCommandRing && ctx->slotNeedsRecreate[slot]) {
        ctx->slotNeedsRecreate[slot] = false;
        if (!recreateCommandListSlot(ctx, slot, true, S_OK, S_OK, waitForValue, err)) {
            return false;
        }
    } else {
        dbgLogDebug("beginCommandListWithWait: begin allocator reset");
        HRESULT hr = ctx->currentAllocator()->Reset();
        if (FAILED(hr)) { err = "beginCommandListWithWait: allocator Reset " + hrText(hr); return false; }
        dbgLogDebug("beginCommandListWithWait: allocator reset ok");
        dbgLogDebug("beginCommandListWithWait: begin list reset");
        hr = ctx->commandList->Reset(ctx->currentAllocator().Get(), nullptr);
        if (FAILED(hr)) {
            const HRESULT firstResetHr = hr;
            dbgLog("beginCommandListWithWait: list Reset failed (%s) fence=%llu slot=%u wait=%llu openLists=%d — attempting recovery (%s)",
                hrText(firstResetHr).c_str(),
                (unsigned long long)ctx->fenceValue,
                (unsigned)slot,
                (unsigned long long)waitForValue,
                gOpenListCount.load(std::memory_order_relaxed),
                deviceStatusText().c_str());
            // Recovery 1: if the list was somehow left in the recording state, close it and retry Reset.
            ctx->commandList->Close();
            hr = ctx->commandList->Reset(ctx->currentAllocator().Get(), nullptr);
            if (FAILED(hr)) {
                // Recovery 2: recreate the slot's command list AND allocator after draining its fence
                // so a poisoned NVIDIA driver allocator cannot cause SetDescriptorHeaps / DispatchMesh AV.
                if (!recreateCommandListSlot(ctx, slot, false, firstResetHr, hr, waitForValue, err)) {
                    return false;
                }
            }
        }
    }
    dbgLogDebug("beginCommandListWithWait: list reset ok");
    dbgLogDebug("beginCommandListWithWait: pre-increment ctx=%p", (void*)ctx);
    ctx->listOpen = 1;
    ctx->inRenderPass = 0;
    ctx->colorTargetsWritten = false;  // 新 command list 从零开始追踪绘制状态
    const int openLists = gOpenListCount.fetch_add(1, std::memory_order_acq_rel) + 1;  // 延迟销毁：登记打开计数，submit 完成前不释放资源
    dbgLogDebug("beginCommandListWithWait: post-increment openList=%d ctx=%p",
        openLists, (void*)ctx);
    ctx->cmdTraceCursor = 0;
    ctx->copyB2TTraceCursor = 0;
    traceCmd(ctx, "beginList", ctx->fenceValue, ctx->currentListSlot, openLists);
    // resourceState and stateCache are guaranteed empty/zeroed on createCommandEncoder
    // and cleared in endCommandList when closing the list.
    ctx->indirectRingCursor = 0;
    ctx->indirectCbvRingCursor = 0;
    ctx->scratchUploadCursor[ctx->currentListSlot] = 0;
    if (ctx->currentListSlot < kCommandRingSize) {
        ctx->scratchReadbackCursor[ctx->currentListSlot] = 0;
    }
    if (!ctx->scratchUploadRetired[ctx->currentListSlot].empty()) {
        enqueueDestroyResources(ctx->scratchUploadRetired[ctx->currentListSlot]);
    }
    // P20 fix：使用 4 个半区（ring x4）确保三帧飞行时安全交替。
    // fenceValue % 4 保证帧 N+2 写入的半区 ≠ 帧 N/N+1 GPU 正在读的半区。
    ctx->drawHeapSlotBase = (UINT)(ctx->fenceValue % kDrawHeapSections) * kDrawHeapPerFrame;
    ctx->nextDrawSlot = 0;
    // RTV/DSV 是 CPU-only 描述符堆：仅在没有其他命令列表同时打开（openLists == 1）时
    // 从 0 复用，防止临时 upload CommandContext 清零并覆盖 sharedCtx 仍引用的活槽位。
    // P24：仅帧级瞬态堆（frameRtvHeap/dsvHeap）清零；rtvHeap 上的 backbuffer RTV
    // 由 allocRtvHandle 持久分配，绝不能覆盖。
    if (openLists == 1) {
        gNextFrameRtv = 0;
        gNextDsv = 0;
    }
    // P64：仅清空当前新开命令列表自己的 RTV/DSV 缓存；Wave 2B: invalidate all cached bindings.
    ctx->rtvCache.clear();
    ctx->dsvCache.clear();
    invalidateCommandStateCaches(ctx);
    ctx->boundDescHeap = nullptr;
    ctx->boundGraphicsRootSig = nullptr;
    ctx->boundComputeRootSig = nullptr;
    bindSingleDescHeap(ctx, gCtx.drawHeap.Get(), true);
    return true;
}

}  // namespace dx12mc
