#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

// Wave 12C+: QPC-bounded _mm_pause() spin-poll before kernel SetEventOnCompletion +
// WaitForSingleObject to cut wakeup jitter on fast frames (improves 1%/0.1% lows).
static const LONGLONG kFenceSpinBudgetUs = readEnvClampedUs("DX12_SPIN_FENCE_US", 600);

static inline bool spinWaitFence(ID3D12Fence* fence, UINT64 value, UINT64& outCompleted) {
    if (kFenceSpinBudgetUs <= 0) {
        outCompleted = fence->GetCompletedValue();
        return outCompleted >= value || outCompleted == UINT64_MAX;
    }
    const LONGLONG deadline = qpcNow() + usToQpcTicks(kFenceSpinBudgetUs);
    for (unsigned iter = 1;; ++iter) {
        cpuSpinPause();
        if ((iter & 63u) == 0u) {
            UINT64 cv = fence->GetCompletedValue();
            if (cv >= value || cv == UINT64_MAX) {
                outCompleted = cv;
                return true;
            }
            if ((iter & 255u) == 0u && qpcNow() >= deadline) {
                outCompleted = cv;
                return false;
            }
        }
    }
}

bool waitForFenceValue(CommandContext* ctx, UINT64 value, UINT64 timeoutNs,
    std::string& err) {
    if (!ctx) { err = "waitForFenceValue: null ctx"; return false; }
    // submitCommandList merges per-list and global signals into gCtx.queueFence;
    // wait on queueFence so drainGpu() / external callers observe the real signal.
    return waitForQueueFenceValue(value, timeoutNs, err);
}

UINT64 currentFenceValue(CommandContext* ctx) {
    return ctx ? ctx->lastSubmitQueueFence : 0;
}

// 全局队列 fence 等待（createFence token 的 awaitCompletion）：等待对象是
// 设备级 queueFence，目标值 = 创建时 queueFenceValue+1，下一次任意 ctx 的
// 提交后完成（官方"共享 encoder 的 submit index"语义）。
// P60：改为每线程复用一个 auto-reset 事件（原实现每次调用 CreateEventW +
// CloseHandle；该路径由 StagedVertexBuffer 每帧大量轮询触发，是 dx12WaitForFence
// 热度来源）。因同一事件上可能残留更早（更低 fence 值）的 SetEventOnCompletion
// 注册，等待返回后必须回读 GetCompletedValue 复核，避免把"更早的值到达"误判为
// 本次目标已完成（否则会提前回收在飞 buffer）。auto-reset 事件在每次
// WaitForSingleObject 消费后自动复位，故复核失败可安全重试。
bool waitForQueueFenceValue(UINT64 value, UINT64 timeoutNs, std::string& err) {
    if (!gCtx.queueFence) {
        err = "waitForQueueFenceValue: queue fence not initialized";
        return false;
    }
    UINT64 cv = gCtx.queueFence->GetCompletedValue();
    dbgLogDebug("waitQFence: value=%llu completed=%llu", (unsigned long long)value,
        (unsigned long long)cv);
    if (cv == UINT64_MAX) {
        err = "waitForQueueFenceValue: device removed (UINT64_MAX) — " + deviceStatusText();
        return false;
    }
    if (cv >= value) return true;
    // P60 快路径：零超时 = 纯轮询（官方 GpuFence.awaitCompletion(0) 语义，官方
    // StagedVertexBuffer 回收 buffer 依赖它）。已确认未完成，直接返回 false，
    // 不创建事件对象——原路径每次都会 CreateEventW/SetEventOnCompletion/
    // WaitForSingleObject(0)/CloseHandle。
    if (timeoutNs == 0) {
        err = "waitForQueueFenceValue: timed out after 0ns";
        return false;
    }
    if (timeoutNs >= 10000ULL && spinWaitFence(gCtx.queueFence.Get(), value, cv)) {
        if (cv == UINT64_MAX) {
            err = "waitForQueueFenceValue: device removed (UINT64_MAX) — " + deviceStatusText();
            return false;
        }
        return true;
    }
    static thread_local HANDLE t_queueFenceEvent = nullptr;
    if (!t_queueFenceEvent) {
        t_queueFenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!t_queueFenceEvent) {
            err = "waitForQueueFenceValue: CreateEvent failed";
            return false;
        }
    }
    // 上限钳制：防止 Long.MAX_VALUE / UINT64_MAX 导致 ~49.7 天永久卡死（defense-in-depth）。
    static constexpr UINT64 kMaxQueueFenceWaitNs = 10'000'000'000ULL;
    UINT64 effectiveTimeoutNs = timeoutNs;
    if (effectiveTimeoutNs > kMaxQueueFenceWaitNs) {
        dbgLog("waitQFence: clamping excessive timeoutNs=%llu to %llu (value=%llu completed=%llu)",
            (unsigned long long)timeoutNs,
            (unsigned long long)kMaxQueueFenceWaitNs,
            (unsigned long long)value,
            (unsigned long long)cv);
        effectiveTimeoutNs = kMaxQueueFenceWaitNs;
    }
    UINT64 ms64 = (effectiveTimeoutNs + 999999ULL) / 1000000ULL;
    DWORD ms = (DWORD)ms64;
    for (;;) {
        HRESULT hr = gCtx.queueFence->SetEventOnCompletion(value, t_queueFenceEvent);
        if (FAILED(hr)) {
            err = "waitForQueueFenceValue: SetEventOnCompletion " + hrText(hr);
            return false;
        }
        DWORD wr = WaitForSingleObject(t_queueFenceEvent, ms);
        // 回读复核：事件可能被同一事件上更早的注册误触发。
        if (gCtx.queueFence->GetCompletedValue() >= value) {
            DBG_LOG_DEBUG("waitQFence: OK value=%llu", (unsigned long long)value);
            return true;
        }
        if (wr != WAIT_OBJECT_0) {
            err = "waitForQueueFenceValue: timed out after " + std::to_string(timeoutNs) + "ns";
            dbgLog("waitQFence: TIMEOUT value=%llu completed=%llu",
                (unsigned long long)value,
                (unsigned long long)gCtx.queueFence->GetCompletedValue());
            return false;
        }
        // 被更早注册误触发：继续等待本次目标值。
    }
}

UINT64 currentQueueFenceValue() {
    return gCtx.queueFenceValue;
}

}  // namespace dx12mc
