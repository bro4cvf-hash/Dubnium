#include "dx12_async_fence_internal.h"

#include <vector>

namespace dx12mc {

AsyncFenceManager::~AsyncFenceManager() {
    shutdown();
}

bool AsyncFenceManager::init(ID3D12Device* device, ID3D12CommandQueue* queue) {
    if (!device || !queue) return false;
    if (m_running.load()) return true;  // 已初始化

    m_queue = queue;
    if (FAILED(device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&m_fence)))) {
        return false;
    }
    // manual-reset：登记新回调时唤醒监控线程。
    m_wakeEvent = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    if (!m_wakeEvent) {
        m_fence.Reset();
        m_queue.Reset();
        return false;
    }
    // auto-reset：监控线程持久化复用，避免每轮 CreateEventW/CloseHandle 内核句柄抖动，
    // 并保证未完成的 SetEventOnCompletion 不会指向已关闭的句柄。
    m_fenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    if (!m_fenceEvent) {
        CloseHandle(m_wakeEvent);
        m_wakeEvent = nullptr;
        m_fence.Reset();
        m_queue.Reset();
        return false;
    }
    m_running.store(true);
    m_monitorThread = std::thread(&AsyncFenceManager::monitorThread, this);
    return true;
}

bool AsyncFenceManager::signal(UINT64 fenceValue) {
    if (!m_fence || !m_queue) return false;
    return SUCCEEDED(m_queue->Signal(m_fence.Get(), fenceValue));
}

UINT64 AsyncFenceManager::completedValue() const {
    return m_fence ? m_fence->GetCompletedValue() : 0;
}

bool AsyncFenceManager::isFenceComplete(UINT64 fenceValue) const {
    return m_fence && m_fence->GetCompletedValue() >= fenceValue;
}

void AsyncFenceManager::wakeMonitor() {
    if (m_wakeEvent) SetEvent(m_wakeEvent);
}

void AsyncFenceManager::registerCallback(UINT64 fenceValue, FenceCallback callback) {
    registerCallback(fenceValue, std::move(callback), 0);
}

void AsyncFenceManager::registerCallback(UINT64 fenceValue, FenceCallback callback,
    UINT64 timeoutMs) {
    if (!callback) return;

    {
        std::lock_guard<std::mutex> lk(m_statsMutex);
        ++m_stats.totalCallbacks;
    }

    // 已完成：立即回调（不进入监控线程）。
    if (isFenceComplete(fenceValue)) {
        {
            std::lock_guard<std::mutex> lk(m_statsMutex);
            ++m_stats.completedCallbacks;
        }
        callback(fenceValue, true);
        return;
    }
    // 未运行（未 init 或已 shutdown）：以失败收尾。
    if (!m_running.load()) {
        callback(fenceValue, false);
        return;
    }

    {
        std::lock_guard<std::mutex> lk(m_mutex);
        PendingCallback p;
        p.fenceValue = fenceValue;
        p.callback = std::move(callback);
        p.timeoutMs = timeoutMs;
        p.startTimeMs = nowMsSteady();
        m_pending[fenceValue] = std::move(p);
    }
    wakeMonitor();
}

void AsyncFenceManager::unregisterCallback(UINT64 fenceValue) {
    std::lock_guard<std::mutex> lk(m_mutex);
    m_pending.erase(fenceValue);
}

AsyncFenceManager::Stats AsyncFenceManager::getStats() const {
    Stats s;
    {
        std::lock_guard<std::mutex> lk(m_statsMutex);
        s = m_stats;
    }
    {
        std::lock_guard<std::mutex> lk(m_mutex);
        s.pendingCallbacks = m_pending.size();
    }
    return s;
}

void AsyncFenceManager::shutdown() {
    if (!m_running.exchange(false)) {
        if (m_monitorThread.joinable()) m_monitorThread.join();
        closeRetiredFenceEventsFor(this);
        return;
    }
    wakeMonitor();
    if (m_monitorThread.joinable()) m_monitorThread.join();

    std::vector<PendingCallback> remaining;
    {
        std::lock_guard<std::mutex> lk(m_mutex);
        remaining.reserve(m_pending.size());
        for (auto& p : m_pending) remaining.push_back(std::move(p.second));
        m_pending.clear();
    }
    for (PendingCallback& p : remaining) {
        if (p.callback) p.callback(p.fenceValue, false);
    }

    // 先释放 fence/queue，再关闭持久化事件句柄与超时退出的线程局部事件句柄，
    // 避免 SetEventOnCompletion 在句柄关闭后触发。
    m_fence.Reset();
    m_queue.Reset();
    if (m_fenceEvent) {
        CloseHandle(m_fenceEvent);
        m_fenceEvent = nullptr;
    }
    if (m_wakeEvent) {
        CloseHandle(m_wakeEvent);
        m_wakeEvent = nullptr;
    }
    closeRetiredFenceEventsFor(this);
}

}  // namespace dx12mc
