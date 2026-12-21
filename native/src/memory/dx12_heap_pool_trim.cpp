#include "dx12_heap_pool_internal.h"
#include "dx12_device.h"

#include <algorithm>

namespace dx12mc::heappool {

void Dx12HeapPool::releasePlacedAllocation(const PlacedHandle& handle, uint64_t currentFrame) {
    if (!handle.valid()) {
        return;
    }

    std::lock_guard<std::mutex> lock(m_mutex);
    if (!m_initialized) {
        return;
    }

    BucketIndex bucket = kBucketDefault;
    if (!heapTypeToBucket(handle.heapType, bucket)) {
        return;
    }

    auto& list = m_buckets[bucket];
    for (auto& entry : list) {
        if (entry.heapId == handle.heapId) {
            if (!entry.allocator.free(handle.offset, handle.size)) {
                dbgLog("[HeapPool] WARN: Failed to free range [off=%llu, size=%llu) on heap #%u",
                       static_cast<unsigned long long>(handle.offset),
                       static_cast<unsigned long long>(handle.size),
                       handle.heapId);
                return;
            }
            if (entry.activeAllocs > 0) {
                --entry.activeAllocs;
            }
            if (m_activePlacedAllocs > 0) {
                --m_activePlacedAllocs;
            }
            if (entry.allocator.isEmpty()) {
                entry.lastEmptyFrame = currentFrame;
            }
            return;
        }
    }

    dbgLog("[HeapPool] WARN: releasePlacedAllocation unknown heap #%u (type=%d)",
           handle.heapId,
           static_cast<int>(handle.heapType));
}

size_t Dx12HeapPool::trimEmptyHeaps(uint64_t currentFrame,
                                    uint64_t minIdleFrames,
                                    bool aggressive,
                                    uint64_t* outBytesFreed) {
    if (outBytesFreed) {
        *outBytesFreed = 0;
    }

    std::lock_guard<std::mutex> lock(m_mutex);
    if (!m_initialized) {
        return 0;
    }

    size_t freedCount = 0;
    uint64_t freedBytes = 0;

    for (auto& bucket : m_buckets) {
        auto it = bucket.begin();
        while (it != bucket.end()) {
            const bool isIdle = it->allocator.isEmpty() && it->activeAllocs == 0;
            const bool expired = aggressive ||
                                 (currentFrame >= it->lastEmptyFrame &&
                                  (currentFrame - it->lastEmptyFrame) >= minIdleFrames);
            if (isIdle && expired) {
                dbgLogInfo("[HeapPool] Trimming empty heap #%u (type=%d, size=%llu MiB, idleFrames=%llu, aggressive=%d)",
                           it->heapId,
                           static_cast<int>(it->heapType),
                           static_cast<unsigned long long>(it->sizeBytes / (1024ull * 1024ull)),
                           static_cast<unsigned long long>(currentFrame >= it->lastEmptyFrame ? (currentFrame - it->lastEmptyFrame) : 0),
                           aggressive ? 1 : 0);
                freedBytes += it->sizeBytes;
                ++freedCount;
                it = bucket.erase(it);
            } else {
                ++it;
            }
        }
    }

    if (outBytesFreed) {
        *outBytesFreed = freedBytes;
    }
    return freedCount;
}

size_t Dx12HeapPool::trimEmptyHeapsDeferred(uint64_t currentFrame,
                                            uint64_t minIdleFrames,
                                            bool aggressive,
                                            std::vector<ID3D12Heap*>& outHeapsToRelease,
                                            uint64_t* outBytesFreed) {
    if (outBytesFreed) {
        *outBytesFreed = 0;
    }

    std::lock_guard<std::mutex> lock(m_mutex);
    if (!m_initialized) {
        return 0;
    }

    size_t freedCount = 0;
    uint64_t freedBytes = 0;

    for (auto& bucket : m_buckets) {
        auto it = bucket.begin();
        while (it != bucket.end()) {
            const bool isIdle = it->allocator.isEmpty() && it->activeAllocs == 0;
            const bool expired = aggressive ||
                                 (currentFrame >= it->lastEmptyFrame &&
                                  (currentFrame - it->lastEmptyFrame) >= minIdleFrames);
            if (isIdle && expired) {
                dbgLogInfo("[HeapPool] Detaching empty heap #%u (type=%d, size=%llu MiB, idleFrames=%llu, aggressive=%d)",
                           it->heapId,
                           static_cast<int>(it->heapType),
                           static_cast<unsigned long long>(it->sizeBytes / (1024ull * 1024ull)),
                           static_cast<unsigned long long>(currentFrame >= it->lastEmptyFrame ? (currentFrame - it->lastEmptyFrame) : 0),
                           aggressive ? 1 : 0);
                if (it->heap) {
                    outHeapsToRelease.push_back(it->heap.Detach());
                }
                freedBytes += it->sizeBytes;
                ++freedCount;
                it = bucket.erase(it);
            } else {
                ++it;
            }
        }
    }

    if (outBytesFreed) {
        *outBytesFreed = freedBytes;
    }
    return freedCount;
}

PoolStats Dx12HeapPool::getStats() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    PoolStats s{};
    for (size_t i = 0; i < kBucketCount; ++i) {
        s.heapCount[i] = m_buckets[i].size();
        for (const auto& entry : m_buckets[i]) {
            s.totalHeapBytes[i] += entry.sizeBytes;
            s.usedBytes[i] += entry.allocator.usedBytes();
        }
    }
    s.placedAllocCount = m_placedAllocCount;
    s.fallbackCount = m_fallbackCount;
    s.activePlacedAllocs = m_activePlacedAllocs;
    return s;
}

// ===========================================================================
// Live VRAM Budget Monitor
// ===========================================================================

VramPressure classifyVramPressure(uint64_t currentUsage, uint64_t budget) {
    if (budget == 0) {
        return VramPressure::Normal;
    }
    const double ratio = static_cast<double>(currentUsage) / static_cast<double>(budget);
    if (ratio >= 0.90) {
        return VramPressure::Critical;
    }
    if (ratio >= 0.75) {
        return VramPressure::Pressure;
    }
    return VramPressure::Normal;
}

size_t recommendedFreeBufferCapBytes(size_t baseCapBytes, VramPressure pressure) {
    switch (pressure) {
        case VramPressure::Normal:   return baseCapBytes;
        case VramPressure::Pressure: return baseCapBytes / 2;
        case VramPressure::Critical: return 0;
        default:                     return baseCapBytes;
    }
}

size_t recommendedAdaptiveFreeBufferCapBytes(size_t baseCapBytes,
                                             size_t maxCapBytes,
                                             const VramBudgetSnapshot& snap) {
    if (snap.pressure == VramPressure::Critical) {
        return 0;
    }
    if (snap.pressure == VramPressure::Pressure) {
        return baseCapBytes / 2;
    }
    if (snap.budgetBytes == 0 || maxCapBytes <= baseCapBytes) {
        return baseCapBytes;
    }
    if (snap.currentUsageBytes >= snap.budgetBytes) {
        return baseCapBytes / 2;
    }
    constexpr uint64_t kOneMiB = 1024ull * 1024ull;
    constexpr uint64_t kMinGrowHeadroomBytes = 256ull * kOneMiB;
    const uint64_t freeHeadroom = snap.budgetBytes - snap.currentUsageBytes;
    const bool lowUsage = (snap.currentUsageBytes <= UINT64_MAX / 100 && snap.budgetBytes <= UINT64_MAX / 60)
        ? (snap.currentUsageBytes * 100 < snap.budgetBytes * 60)
        : (static_cast<double>(snap.currentUsageBytes) < static_cast<double>(snap.budgetBytes) * 0.60);
    if (lowUsage && freeHeadroom >= kMinGrowHeadroomBytes) {
        const uint64_t headroomQuarter = freeHeadroom / 4;
        const size_t rawCap = (headroomQuarter >= static_cast<uint64_t>(maxCapBytes))
            ? maxCapBytes
            : std::max(baseCapBytes, static_cast<size_t>(headroomQuarter));
        const size_t alignedCap = (rawCap / static_cast<size_t>(kOneMiB)) * static_cast<size_t>(kOneMiB);
        return std::max(baseCapBytes, alignedCap);
    }
    return baseCapBytes;
}

VramBudgetSnapshot queryVramBudgetCached(IDXGIAdapter3* adapter3) {
    VramBudgetSnapshot snap{};
    if (!adapter3) {
        return snap;
    }

    DXGI_QUERY_VIDEO_MEMORY_INFO info{};
    if (FAILED(adapter3->QueryVideoMemoryInfo(0, DXGI_MEMORY_SEGMENT_GROUP_LOCAL, &info))) {
        return snap;
    }

    snap.supported = true;
    snap.budgetBytes = info.Budget;
    snap.currentUsageBytes = info.CurrentUsage;
    snap.usageRatio = (info.Budget > 0)
        ? (static_cast<double>(info.CurrentUsage) / static_cast<double>(info.Budget))
        : 0.0;
    snap.pressure = classifyVramPressure(info.CurrentUsage, info.Budget);
    return snap;
}

VramBudgetSnapshot queryVramBudget(IDXGIAdapter* adapter, bool /*isUma*/) {
    if (!adapter) {
        return VramBudgetSnapshot{};
    }

    ComPtr<IDXGIAdapter3> adapter3;
    if (FAILED(adapter->QueryInterface(IID_PPV_ARGS(&adapter3))) || !adapter3) {
        return VramBudgetSnapshot{};
    }
    return queryVramBudgetCached(adapter3.Get());
}

}  // namespace dx12mc::heappool
