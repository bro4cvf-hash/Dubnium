#include "dx12_async_fence.h"

#include <chrono>
#include <vector>

namespace dx12mc {

namespace {

UINT64 nowMsSteady() {
    using namespace std::chrono;
    return (UINT64)duration_cast<milliseconds>(
        steady_clock::now().time_since_epoch()).count();
}

struct RetiredFenceEvent {
    const AsyncFenceManager* owner = nullptr;
    HANDLE handle = nullptr;
    UINT64 armedFenceValue = 0;
};

std::mutex g_retiredEventsMutex;
std::vector<RetiredFenceEvent> g_retiredEvents;

void retireFenceEvent(const AsyncFenceManager* owner, HANDLE handle, UINT64 armedFenceValue) {
    if (!handle) return;
    std::lock_guard<std::mutex> lk(g_retiredEventsMutex);
    g_retiredEvents.push_back({owner, handle, armedFenceValue});
}

void closeRetiredFenceEventsFor(const AsyncFenceManager* owner) {
    std::vector<HANDLE> toClose;
    {
        std::lock_guard<std::mutex> lk(g_retiredEventsMutex);
        for (auto it = g_retiredEvents.begin(); it != g_retiredEvents.end();) {
            if (it->owner == owner) {
                toClose.push_back(it->handle);
                it = g_retiredEvents.erase(it);
            } else {
                ++it;
            }
        }
    }
    for (HANDLE h : toClose) {
        if (h) CloseHandle(h);
    }
}

}  // namespace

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

bool AsyncFenceManager::waitFence(UINT64 fenceValue, UINT64 timeoutMs) {
    if (!m_fence) return false;
    if (isFenceComplete(fenceValue)) return true;

    struct ThreadLocalEvent {
        HANDLE handle = nullptr;
        bool armed = false;
        const AsyncFenceManager* armedOwner = nullptr;
        UINT64 armedValue = 0;
        HANDLE get() {
            if (!handle) {
                handle = CreateEventW(nullptr, FALSE, FALSE, nullptr);
            }
            return handle;
        }
        void clearIfComplete(const AsyncFenceManager* owner, UINT64 completed) {
            if (armed && armedOwner == owner && completed >= armedValue) {
                armed = false;
                armedOwner = nullptr;
                armedValue = 0;
            }
        }
        ~ThreadLocalEvent() {
            if (handle) {
                if (armed) {
                    // 此前 SetEventOnCompletion 超时且未确认完成：交给所属 manager 在
                    // shutdown() 释放 fence/queue 后统一关闭，避免线程退出后 D3D12 向已关闭句柄发信号。
                    retireFenceEvent(armedOwner, handle, armedValue);
                } else {
                    CloseHandle(handle);
                }
                handle = nullptr;
                armed = false;
                armedOwner = nullptr;
                armedValue = 0;
            }
        }
    };
    thread_local ThreadLocalEvent tlsEvent;

    if (tlsEvent.armed && tlsEvent.armedOwner != this) {
        retireFenceEvent(tlsEvent.armedOwner, tlsEvent.handle, tlsEvent.armedValue);
        tlsEvent.handle = nullptr;
        tlsEvent.armed = false;
        tlsEvent.armedOwner = nullptr;
        tlsEvent.armedValue = 0;
    }

    HANDLE ev = tlsEvent.get();
    if (!ev) return false;

    const UINT64 deadlineMs = timeoutMs == 0 ? 0 : (nowMsSteady() + timeoutMs);
    for (;;) {
        const UINT64 completed = completedValue();
        if (completed >= fenceValue) {
            tlsEvent.clearIfComplete(this, completed);
            return true;
        }
        ResetEvent(ev);
        if (FAILED(m_fence->SetEventOnCompletion(fenceValue, ev))) {
            const UINT64 nowCompleted = completedValue();
            tlsEvent.clearIfComplete(this, nowCompleted);
            return nowCompleted >= fenceValue;
        }
        if (!tlsEvent.armed || fenceValue > tlsEvent.armedValue) {
            tlsEvent.armedValue = fenceValue;
        }
        tlsEvent.armed = true;
        tlsEvent.armedOwner = this;
        DWORD waitMs = INFINITE;
        if (timeoutMs != 0) {
            const UINT64 now = nowMsSteady();
            if (now >= deadlineMs) {
                const UINT64 nowCompleted = completedValue();
                tlsEvent.clearIfComplete(this, nowCompleted);
                return nowCompleted >= fenceValue;
            }
            const UINT64 rem = deadlineMs - now;
            waitMs = rem > 0xFFFFFFF0ULL ? 0xFFFFFFF0ULL : (DWORD)rem;
        }
        const DWORD r = WaitForSingleObject(ev, waitMs);
        if (r == WAIT_TIMEOUT) {
            const UINT64 nowCompleted = completedValue();
            tlsEvent.clearIfComplete(this, nowCompleted);
            return nowCompleted >= fenceValue;
        }
        if (r != WAIT_OBJECT_0) {
            return false;
        }
        // 循环复查：防止同一线程上此前超时的 SetEventOnCompletion 延迟触发造成误判。
    }
}

void AsyncFenceManager::processCompletedFences() {
    struct Completed {
        UINT64 value = 0;
        FenceCallback callback;
        bool success = false;
        UINT64 waitedUs = 0;
    };
    std::vector<Completed> toInvoke;

    {
        std::lock_guard<std::mutex> lk(m_mutex);
        const UINT64 completed = m_fence ? m_fence->GetCompletedValue() : 0;
        const UINT64 now = nowMsSteady();
        for (auto it = m_pending.begin(); it != m_pending.end();) {
            const bool done = completed >= it->first;
            const bool timedOut = it->second.timeoutMs > 0
                && (now - it->second.startTimeMs) >= it->second.timeoutMs;
            if (done || timedOut) {
                Completed c;
                c.value = it->first;
                c.callback = std::move(it->second.callback);
                c.success = done;
                c.waitedUs = (now - it->second.startTimeMs) * 1000ULL;
                toInvoke.push_back(std::move(c));
                it = m_pending.erase(it);
            } else {
                ++it;
            }
        }
    }

    if (!toInvoke.empty()) {
        std::lock_guard<std::mutex> lk(m_statsMutex);
        for (const Completed& c : toInvoke) {
            ++m_stats.completedCallbacks;
            if (!c.success) ++m_stats.timedOutCallbacks;
            m_stats.avgWaitTimeUs = (m_stats.avgWaitTimeUs + c.waitedUs) / 2;
        }
    }
    // 回调在锁外调用：允许回调内再次 register/unregister，避免自锁死。
    for (Completed& c : toInvoke) {
        if (c.callback) c.callback(c.value, c.success);
    }
}

void AsyncFenceManager::monitorThread() {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_NORMAL);

    while (m_running.load()) {
        // 找最早的待完成 fence value。
        UINT64 minValue = UINT64_MAX;
        {
            std::lock_guard<std::mutex> lk(m_mutex);
            for (const auto& p : m_pending) {
                if (p.first < minValue) minValue = p.first;
            }
        }

        if (minValue == UINT64_MAX) {
            // 无待处理回调：睡到有新登记（wakeEvent）或超时再检查。
            WaitForSingleObject(m_wakeEvent, 100);
            ResetEvent(m_wakeEvent);
            continue;
        }

        if (!m_fenceEvent) {
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
            continue;
        }
        ResetEvent(m_fenceEvent);
        if (FAILED(m_fence->SetEventOnCompletion(minValue, m_fenceEvent))) {
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
            continue;
        }

        // 精准等待：fence 完成 或 有新登记 或 超时（用于重算最早值/处理超时）。
        HANDLE handles[2] = { m_fenceEvent, m_wakeEvent };
        DWORD r = WaitForMultipleObjects(2, handles, FALSE, 100);

        if (r == WAIT_OBJECT_0 || r == WAIT_TIMEOUT) {
            processCompletedFences();
        } else if (r == WAIT_OBJECT_0 + 1) {
            ResetEvent(m_wakeEvent);
            processCompletedFences();
        }
    }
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
