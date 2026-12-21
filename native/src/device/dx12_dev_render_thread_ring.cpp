#include "dx12_device_internal.h"

// ---------------------------------------------------------------------------
// P33 async：独立的 C++ 渲染线程 — SPSC submit ring & Present fence state
// ---------------------------------------------------------------------------

namespace dx12mc::dev {

const LONGLONG kAsyncEventSpinBudgetUs = readEnvClampedUs("DX12_SPIN_ASYNC_US", 250);
const LONGLONG kPresentSpinBudgetUs = readEnvClampedUs("DX12_SPIN_PRESENT_US", 200);
const LONGLONG kRenderWakeSpinBudgetUs = readEnvClampedUs("DX12_SPIN_WAKE_US", 200);

void SpscSubmitRing::reset() {
    head.store(0, std::memory_order_relaxed);
    tail.store(0, std::memory_order_relaxed);
    submittedSeq.store(0, std::memory_order_relaxed);
    presentedSeq.store(0, std::memory_order_relaxed);
    lastEnqueuedSeq.store(0, std::memory_order_relaxed);
    consumerSleeping.store(false, std::memory_order_relaxed);
    producerSleeping.store(false, std::memory_order_relaxed);
    nextSeq = 0;
    for (size_t i = 0; i < kCap; ++i) entries[i] = SubmitEntry{};
}

void SpscSubmitRing::notifyConsumer() {
    std::atomic_thread_fence(std::memory_order_seq_cst);
    if (consumerSleeping.load(std::memory_order_acquire) && evtWork) {
        SetEvent(evtWork);
    }
}

void SpscSubmitRing::notifyProducer() {
    std::atomic_thread_fence(std::memory_order_seq_cst);
    if (producerSleeping.load(std::memory_order_acquire) && evtSpace) {
        SetEvent(evtSpace);
    }
}

bool SpscSubmitRing::tryPop(SubmitEntry& out) {
    const uint64_t t = tail.load(std::memory_order_relaxed);
    const uint64_t h = head.load(std::memory_order_acquire);
    if (t == h) return false;
    out = entries[t & kMask];
    tail.store(t + 1, std::memory_order_release);
    notifyProducer();
    return true;
}

bool SpscSubmitRing::waitForSeq(const std::atomic<uint64_t>& seqAtom, uint64_t target,
    uint64_t timeoutMs, LONGLONG spinBudgetUs) {
    if (target == 0 || seqAtom.load(std::memory_order_acquire) >= target) return true;
    if (!gRenderRunning.load(std::memory_order_acquire)) return false;
    if (timeoutMs > 0 && spinBudgetUs > 0) {
        const LONGLONG deadline = qpcNow() + usToQpcTicks(spinBudgetUs);
        for (unsigned iter = 1;; ++iter) {
            cpuSpinPause();
            if (seqAtom.load(std::memory_order_acquire) >= target) return true;
            if (!gRenderRunning.load(std::memory_order_acquire)) return false;
            if ((iter & 63u) == 0u && qpcNow() >= deadline) break;
        }
    }
    const double startMs = nowMs();
    while (seqAtom.load(std::memory_order_acquire) < target) {
        if (!gRenderRunning.load(std::memory_order_acquire)) return false;
        const double elapsed = nowMs() - startMs;
        if (elapsed >= (double)timeoutMs) return false;
        const DWORD remain = (DWORD)std::max(1.0, (double)timeoutMs - elapsed);
        producerSleeping.store(true, std::memory_order_seq_cst);
        if (seqAtom.load(std::memory_order_acquire) >= target ||
            !gRenderRunning.load(std::memory_order_acquire)) {
            producerSleeping.store(false, std::memory_order_relaxed);
            return seqAtom.load(std::memory_order_acquire) >= target;
        }
        if (evtSpace) WaitForSingleObject(evtSpace, remain);
        producerSleeping.store(false, std::memory_order_relaxed);
    }
    return true;
}

bool SpscSubmitRing::push(SubmitEntry entry, uint64_t timeoutMs) {
    const uint64_t h = head.load(std::memory_order_relaxed);
    if (h - tail.load(std::memory_order_acquire) >= kCap) {
        if (kAsyncEventSpinBudgetUs > 0) {
            const LONGLONG deadline = qpcNow() + usToQpcTicks(kAsyncEventSpinBudgetUs);
            for (unsigned iter = 1;; ++iter) {
                cpuSpinPause();
                if (h - tail.load(std::memory_order_acquire) < kCap) break;
                if (!gRenderRunning.load(std::memory_order_acquire)) return false;
                if ((iter & 63u) == 0u && qpcNow() >= deadline) break;
            }
        }
        const double startMs = nowMs();
        while (h - tail.load(std::memory_order_acquire) >= kCap) {
            if (!gRenderRunning.load(std::memory_order_acquire)) return false;
            const double elapsed = nowMs() - startMs;
            if (elapsed >= (double)timeoutMs) return false;
            const DWORD remain = (DWORD)std::max(1.0, (double)timeoutMs - elapsed);
            producerSleeping.store(true, std::memory_order_seq_cst);
            if (h - tail.load(std::memory_order_acquire) < kCap ||
                !gRenderRunning.load(std::memory_order_acquire)) {
                producerSleeping.store(false, std::memory_order_relaxed);
                break;
            }
            if (evtSpace) WaitForSingleObject(evtSpace, remain);
            producerSleeping.store(false, std::memory_order_relaxed);
        }
        if (h - tail.load(std::memory_order_acquire) >= kCap) return false;
    }
    if (entry.kind != SubmitKind::Shutdown) {
        entry.seq = ++nextSeq;
        entries[h & kMask] = entry;
        lastEnqueuedSeq.store(entry.seq, std::memory_order_release);
    } else {
        entry.seq = nextSeq;
        entries[h & kMask] = entry;
    }
    head.store(h + 1, std::memory_order_release);
    notifyConsumer();
    return true;
}

SpscSubmitRing gSpscRing;

MmcssGuard::MmcssGuard() {
    static HMODULE sAvrt = LoadLibraryW(L"avrt.dll");
    if (!sAvrt) return;
    static SetFn sSet = reinterpret_cast<SetFn>(
        GetProcAddress(sAvrt, "AvSetMmThreadCharacteristicsW"));
    static RevertFn sRevert = reinterpret_cast<RevertFn>(
        GetProcAddress(sAvrt, "AvRevertMmThreadCharacteristics"));
    if (!sSet || !sRevert) return;
    DWORD taskIdx = 0;
    HANDLE h = sSet(L"Games", &taskIdx);
    if (h) {
        handle = h;
        revertFn = sRevert;
    }
}

MmcssGuard::~MmcssGuard() {
    if (handle && revertFn) revertFn(handle);
}

// P48（多帧飞行）：Present 完成护栏。
// 主线程不再每帧等 Present 返回，因此它可能在上一帧 Present 尚未完成时就去
// acquire 下一个 back buffer。GetCurrentBackBufferIndex 只在 Present 之后轮转，
// 提前 acquire 会拿到同一个 buffer（两帧写同一处 → 闪帧/撕裂）。
// acquireSurface 在真正 acquire 前等待「已提交帧数 == 已完成 Present 帧数」，
// 通常为 0ms（主线程录制耗时 ≫ 渲染线程 Present 耗时）。
std::mutex gPresentMtx;
std::condition_variable gPresentCv;
UINT64 gSubmittedFrames = 0;   // 已完成 ExecuteCommandLists 的帧数
UINT64 gPresentedFrames = 0;   // 已完成 Present 的帧数
std::atomic<UINT64> gSubmittedFramesAtomic{0};
std::atomic<uint32_t> gPresentWaiters{0};

}  // namespace dx12mc::dev
