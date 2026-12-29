#pragma once

// Zero-overhead hot-path mutex contention timer for DirectXmod.
// Fast path (uncontended): single try_lock(), zero QPC calls, zero atomic writes.
// Slow path (contended): measures lock wait duration with QPC into relaxed atomics.

#include <atomic>
#include <cstdint>
#include <mutex>

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

namespace dx12mc {

enum Dx12MutexId : int {
    kMtxEntities = 0,
    kMtxBlockEntities = 1,
    kMtxScenePending = 2,
    kMtxPresent = 3,
    kMtxCount = 4
};

struct MutexWaitCounters {
    std::atomic<uint64_t> waitTicks[kMtxCount]{};
    std::atomic<uint64_t> contentions[kMtxCount]{};
};

inline MutexWaitCounters& mutexWaitCounters() {
    static MutexWaitCounters sCounters;
    return sCounters;
}

inline int64_t timedLockQpcNow() {
    LARGE_INTEGER li{};
    QueryPerformanceCounter(&li);
    return li.QuadPart;
}

inline double timedLockQpcToUsFactor() {
    static const double sFactor = []() {
        LARGE_INTEGER f{};
        QueryPerformanceFrequency(&f);
        return f.QuadPart > 0 ? (1000000.0 / static_cast<double>(f.QuadPart)) : 0.0;
    }();
    return sFactor;
}

class TimedLockGuard {
public:
    TimedLockGuard(std::mutex& mtx, Dx12MutexId id) : mtx_(mtx) {
        if (mtx_.try_lock()) {
            return;
        }
        const int64_t t0 = timedLockQpcNow();
        mtx_.lock();
        const int64_t dt = timedLockQpcNow() - t0;
        MutexWaitCounters& c = mutexWaitCounters();
        if (dt > 0) {
            c.waitTicks[id].fetch_add(static_cast<uint64_t>(dt), std::memory_order_relaxed);
        }
        c.contentions[id].fetch_add(1u, std::memory_order_relaxed);
    }

    ~TimedLockGuard() {
        mtx_.unlock();
    }

    TimedLockGuard(const TimedLockGuard&) = delete;
    TimedLockGuard& operator=(const TimedLockGuard&) = delete;

private:
    std::mutex& mtx_;
};

// Writes out[0..3] = wait duration in microseconds, out[4..7] = contention count,
// then resets all counters to 0. Safe to call from background spike logger thread.
inline void readAndResetMutexWaitStats(int64_t out[kMtxCount * 2]) {
    MutexWaitCounters& c = mutexWaitCounters();
    const double usPerTick = timedLockQpcToUsFactor();
    for (int i = 0; i < kMtxCount; ++i) {
        const uint64_t ticks = c.waitTicks[i].exchange(0u, std::memory_order_relaxed);
        const uint64_t cnt = c.contentions[i].exchange(0u, std::memory_order_relaxed);
        out[i] = static_cast<int64_t>(static_cast<double>(ticks) * usPerTick);
        out[kMtxCount + i] = static_cast<int64_t>(cnt);
    }
}

}  // namespace dx12mc
