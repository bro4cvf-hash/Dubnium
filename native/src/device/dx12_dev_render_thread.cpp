#include "dx12_device_internal.h"
#include "dx12_timed_lock.h"

namespace dx12mc::dev {

// 渲染线程函数
DWORD WINAPI renderThreadFunc(LPVOID /*param*/) {
    // 主线程每帧都会阻塞等待本线程完成提交，因此本线程处于帧关键路径上。
    // Wave 9B: boost render/present thread to ABOVE_NORMAL + MMCSS + soft ideal core
    // so background chunk meshing / GC workers cannot preempt frame submission or Present.
    boostCurrentThreadMmcss("render");

    static const bool sProf = (getenv("DX12_PROF") != nullptr);

    // P33 诊断：记录渲染线程 OS 线程 id，便于与崩溃报告里的 tid 对照，
    // 判断异常发生在渲染线程还是主线程。
    dbgLogInfo("renderThread: started tid=%lu mode=spsc",
        (unsigned long)GetCurrentThreadId());

    {
        while (true) {
            SubmitEntry entry{};
            bool got = gSpscRing.tryPop(entry);
            double idleWaitMs = 0.0;
            if (!got) {
                const double tIdle0 = sProf ? nowMs() : 0.0;
                if (kRenderWakeSpinBudgetUs > 0) {
                    const LONGLONG deadline = qpcNow() + usToQpcTicks(kRenderWakeSpinBudgetUs);
                    for (unsigned iter = 1;; ++iter) {
                        cpuSpinPause();
                        if (gSpscRing.tryPop(entry)) { got = true; break; }
                        if (!gRenderRunning.load(std::memory_order_acquire)) return 0;
                        if ((iter & 63u) == 0u && qpcNow() >= deadline) break;
                    }
                }
                while (!got) {
                    if (!gRenderRunning.load(std::memory_order_acquire)) return 0;
                    gSpscRing.consumerSleeping.store(true, std::memory_order_seq_cst);
                    if (gSpscRing.tryPop(entry)) {
                        gSpscRing.consumerSleeping.store(false, std::memory_order_relaxed);
                        got = true;
                        break;
                    }
                    if (!gRenderRunning.load(std::memory_order_acquire)) {
                        gSpscRing.consumerSleeping.store(false, std::memory_order_relaxed);
                        return 0;
                    }
                    WaitForSingleObject(gSpscRing.evtWork, 500);
                    gSpscRing.consumerSleeping.store(false, std::memory_order_relaxed);
                    got = gSpscRing.tryPop(entry);
                }
                if (sProf) idleWaitMs = nowMs() - tIdle0;
            }

            if (entry.kind == SubmitKind::Shutdown) {
                gSpscRing.notifyProducer();
                return 0;
            }
            if (entry.kind == SubmitKind::Flush) {
                gSpscRing.submittedSeq.store(entry.seq, std::memory_order_release);
                gSpscRing.presentedSeq.store(entry.seq, std::memory_order_release);
                gSpscRing.notifyProducer();
                continue;
            }

            CommandContext* ctx = entry.ctx;
            Dx12Surface* s = entry.surface ? entry.surface : getActiveSurface();
            const int bbIdx = entry.backBufferIdx;
            const int submitSlot = (int)entry.listSlot;
            const double tProfWait1 = sProf ? nowMs() : 0.0;

            UINT64 value = 0;
            if (!ctx) {
                dbgLog("renderThread(spsc): null ctx");
            } else if (!entry.hasClosedList) {
                UINT64 qfv = gCtx.queueFenceValue.load(std::memory_order_acquire);
                value = qfv > 0 ? qfv : 1;
            } else {
                std::string submitErr;
                value = submitCommandListSlot(ctx, entry.listSlot, s, bbIdx, true, submitErr);
                if (value == 0) {
                    dbgLog("renderThread(spsc): submitCommandListSlot FAILED: %s", submitErr.c_str());
                }
            }
            const double tProfSubmit1 = sProf ? nowMs() : 0.0;

            if (value == 0) {
                if (s && bbIdx >= 0) {
                    s->cachedNextBackBufferIndex.store(bbIdx, std::memory_order_release);
                }
                gSpscRing.submittedSeq.store(entry.seq, std::memory_order_release);
                gSpscRing.presentedSeq.store(entry.seq, std::memory_order_release);
                gSpscRing.notifyProducer();
                continue;
            }

            if (entry.hasClosedList) {
                reflexRecordSubmitFence(reflexSubmittedFrameId(), value);
            }
            gAsyncOwnsPresent.store(true, std::memory_order_release);
            const UINT64 submittedNow = gSubmittedFramesAtomic.fetch_add(1, std::memory_order_seq_cst) + 1;
            if (gPresentWaiters.load(std::memory_order_acquire) > 0) {
                TimedLockGuard lk(gPresentMtx, kMtxPresent);
                gSubmittedFrames = submittedNow;
                gPresentCv.notify_all();
            }
            gSpscRing.submittedSeq.store(entry.seq, std::memory_order_release);
            gSpscRing.notifyProducer();

            renderThreadFinishFrame(ctx, s, bbIdx, submitSlot, value,
                sProf, tProfWait1, tProfWait1, tProfSubmit1, idleWaitMs, /*spscMode=*/true);

            gSpscRing.presentedSeq.store(entry.seq, std::memory_order_release);
            gSpscRing.notifyProducer();
        }
    }

    return 0;
}

}  // namespace dx12mc::dev

namespace dx12mc {
using namespace dev;

// P33 async renderer thread（外部可访问，供 destroySurface 调用）
std::thread gRenderThread;
// P33：渲染线程运行标志（外部可访问）
std::atomic<bool> gRenderRunning{false};
// P33：当前正在处理的 ctx（外部可访问，供诊断读回检测 ASYNC 管道活跃）
std::atomic<CommandContext*> gAsyncRenderCtx{nullptr};
// P33：本帧 Present 已由渲染线程完成（Java 侧 present() 需跳过，避免重复 Present）
std::atomic<bool> gAsyncOwnsPresent{false};

// P48（多帧飞行）：等待所有已提交帧完成 Present。
// 主线程的 back buffer acquire 已推迟到 blit 之前（见 Dx12GpuSurface），
// 此时上一帧 Present 通常早已完成（渲染线程耗时 ≪ 主线程录制耗时）→ 通常 0ms。
// 若渲染线程落后则在此短暂阻塞——这是必要的正确性保证：GetCurrentBackBufferIndex
// 只在 Present 之后轮转，提前 acquire 会拿到同一个 back buffer（两帧写同一处
// → 闪帧/撕裂）。超时（100ms）后放行并告警，避免渲染线程异常时主线程永久挂起。
void waitForPendingPresentsBounded(UINT maxInFlight) {
    if (!gRenderRunning.load(std::memory_order_acquire)) return;
    // Clamp against swapchain backbuffer count (leave at least 1 buffer free).
    const UINT cap = (kSurfaceBufferCount > 1) ? (kSurfaceBufferCount - 1) : 1;
    const UINT allowed = std::min<UINT>(maxInFlight, cap);
    // Lock-free fast path + brief spin before taking gPresentMtx / waiting on CV.
    if (gSubmittedFramesAtomic.load(std::memory_order_acquire) <=
        gPresentedFramesAtomic.load(std::memory_order_acquire) + allowed) {
        return;
    }
    if (kPresentSpinBudgetUs > 0) {
        const LONGLONG deadline = qpcNow() + usToQpcTicks(kPresentSpinBudgetUs);
        for (unsigned iter = 1;; ++iter) {
            cpuSpinPause();
            if (!gRenderRunning.load(std::memory_order_acquire)) return;
            if (gSubmittedFramesAtomic.load(std::memory_order_acquire) <=
                gPresentedFramesAtomic.load(std::memory_order_acquire) + allowed) {
                return;
            }
            if ((iter & 255u) == 0u && qpcNow() >= deadline) break;
        }
    }
    struct WaiterGuard {
        WaiterGuard() { gPresentWaiters.fetch_add(1, std::memory_order_seq_cst); }
        ~WaiterGuard() { gPresentWaiters.fetch_sub(1, std::memory_order_release); }
    };
    std::unique_lock<std::mutex> lk(gPresentMtx, std::defer_lock);
    if (!lk.try_lock()) {
        const int64_t tLock0 = timedLockQpcNow();
        lk.lock();
        const int64_t dtLock = timedLockQpcNow() - tLock0;
        MutexWaitCounters& mc = mutexWaitCounters();
        if (dtLock > 0) {
            mc.waitTicks[kMtxPresent].fetch_add(static_cast<uint64_t>(dtLock), std::memory_order_relaxed);
        }
        mc.contentions[kMtxPresent].fetch_add(1u, std::memory_order_relaxed);
    }
    WaiterGuard waiterGuard;
    auto donePred = [allowed] {
        return gSubmittedFramesAtomic.load(std::memory_order_acquire) <=
                   gPresentedFramesAtomic.load(std::memory_order_acquire) + allowed ||
               !gRenderRunning.load(std::memory_order_acquire);
    };
    if (donePred()) return;
    const double tWaitStart = nowMs();
    if (!gPresentCv.wait_for(lk, std::chrono::milliseconds(100), donePred)) {
        const double elapsedMs = nowMs() - tWaitStart;
        static std::atomic<ULONGLONG> sLastPresentTimeoutLogMs{0};
        const ULONGLONG now = GetTickCount64();
        ULONGLONG prev = sLastPresentTimeoutLogMs.load(std::memory_order_relaxed);
        if (now - prev >= 2000 && sLastPresentTimeoutLogMs.compare_exchange_strong(prev, now)) {
            const UINT64 qf = gCtx.queueFenceValue.load(std::memory_order_relaxed);
            const UINT64 done = gCtx.queueFence ? gCtx.queueFence->GetCompletedValue() : 0ULL;
            const UINT64 subSnap = gSubmittedFramesAtomic.load(std::memory_order_relaxed);
            const UINT64 preSnap = gPresentedFramesAtomic.load(std::memory_order_relaxed);
            fprintf(stderr, "[dx12] [W11] waitForPendingPresents: TIMEOUT %.1fms submitted=%llu presented=%llu allowed=%u qf=%llu completed=%llu\n",
                elapsedMs,
                (unsigned long long)subSnap,
                (unsigned long long)preSnap,
                allowed,
                (unsigned long long)qf,
                (unsigned long long)done);
            fflush(stderr);
            dbgLog("[W11] waitForPendingPresents: TIMEOUT %.1fms submitted=%llu presented=%llu allowed=%u qf=%llu completed=%llu",
                elapsedMs,
                (unsigned long long)subSnap,
                (unsigned long long)preSnap,
                allowed,
                (unsigned long long)qf,
                (unsigned long long)done);
        }
    }
}

void waitForPendingPresents() {
    waitForPendingPresentsBounded(0);
}

// 在队列上信号一个新的全局 fence 并返回其值。
// DLSS-G 一次提交后要连续 Present 多张生成帧 + 真实帧；全部 Present 完成后
// 用同一个 fence 标记所有使用过的 back buffer，destroySurface 等待该值即可
// 确保 display controller 不再持有任何一张。
UINT64 signalQueueFence() {
    if (!gCtx.queue || !gCtx.queueFence) return gCtx.queueFenceValue;
    UINT64 value = ++gCtx.queueFenceValue;
    if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), value))) {
        dbgLog("signalQueueFence: Signal failed value=%llu",
            (unsigned long long)value);
    }
    return value;
}

// 等待渲染线程完成当前帧：信号 beginFrame + 等 submitDone，不销毁线程本身。
// 用于 destroySurface 场景：确保渲染线程不再并发操作 swapchain 后再调用 deviceWaitIdle。
void waitForRenderThreadSubmit() {
    if (!gRenderRunning || !gRenderThread.joinable()) return;
    const uint64_t target = gSpscRing.lastEnqueuedSeq.load(std::memory_order_acquire);
    if (target > 0 && !gSpscRing.waitForSeq(gSpscRing.presentedSeq, target, 10000, kPresentSpinBudgetUs)) {
        dbgLog("waitForRenderThreadSubmit(spsc): timeout target=%llu presented=%llu",
            (unsigned long long)target,
            (unsigned long long)gSpscRing.presentedSeq.load(std::memory_order_relaxed));
    }
    waitForPendingPresents();
}

}  // namespace dx12mc
