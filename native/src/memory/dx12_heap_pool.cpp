#include "dx12_heap_pool_internal.h"
#include "dx12_device.h"

#include <atomic>

namespace dx12mc::heappool {

// ===========================================================================
// Dx12HeapPool
// ===========================================================================

Dx12HeapPool::~Dx12HeapPool() {
    shutdown();
}

bool Dx12HeapPool::heapTypeToBucket(D3D12_HEAP_TYPE type, BucketIndex& outBucket) {
    switch (type) {
        case D3D12_HEAP_TYPE_DEFAULT:
            outBucket = kBucketDefault;
            return true;
        case D3D12_HEAP_TYPE_UPLOAD:
            outBucket = kBucketUpload;
            return true;
        case D3D12_HEAP_TYPE_READBACK:
            outBucket = kBucketReadback;
            return true;
        default:
            return false;
    }
}

UINT64 Dx12HeapPool::blockSizeForBucket(BucketIndex bucket) {
    switch (bucket) {
        case kBucketDefault:  return kDefaultHeapBlockBytes;
        case kBucketUpload:   return kUploadHeapBlockBytes;
        case kBucketReadback: return kReadbackHeapBlockBytes;
        default:              return 0;
    }
}

bool Dx12HeapPool::hasIncompatibleFlags(D3D12_HEAP_FLAGS flags) {
    // Allow NONE, ALLOW_ONLY_BUFFERS, and CREATE_NOT_ZEROED (Wait: keep strict
    // so callers don't accidentally pass SHARED/CROSS_ADAPTER/DENY_BUFFERS).
    constexpr D3D12_HEAP_FLAGS kIncompatibleMask =
        D3D12_HEAP_FLAG_SHARED |
        D3D12_HEAP_FLAG_SHARED_CROSS_ADAPTER |
        D3D12_HEAP_FLAG_DENY_BUFFERS |
        D3D12_HEAP_FLAG_ALLOW_DISPLAY |
        D3D12_HEAP_FLAG_ALLOW_ONLY_NON_RT_DS_TEXTURES |
        D3D12_HEAP_FLAG_ALLOW_ONLY_RT_DS_TEXTURES;
    return (flags & kIncompatibleMask) != 0;
}

void Dx12HeapPool::init(ID3D12Device* device,
                        IDXGIAdapter* adapter,
                        bool isUma,
                        uint64_t dedicatedVramBytes,
                        D3D12_RESOURCE_HEAP_TIER heapTier) {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (m_initialized) {
        return;
    }
    m_device = device;
    m_adapter = adapter;
    m_isUma = isUma;
    m_dedicatedVramBytes = dedicatedVramBytes;
    m_heapTier = heapTier;
    m_initialized = (device != nullptr);
    m_nextHeapId = 1;
    m_placedAllocCount = 0;
    m_fallbackCount = 0;
    m_activePlacedAllocs = 0;

    if (m_initialized) {
        dbgLogInfo("[HeapPool] Initialized (UMA=%d, vram=%.1f MiB, heapTier=%d, block=%llu/%llu/%llu MiB, threshold=%llu MiB)",
                   isUma ? 1 : 0,
                   static_cast<double>(dedicatedVramBytes) / (1024.0 * 1024.0),
                   static_cast<int>(heapTier),
                   static_cast<unsigned long long>(kDefaultHeapBlockBytes / (1024ull * 1024ull)),
                   static_cast<unsigned long long>(kUploadHeapBlockBytes / (1024ull * 1024ull)),
                   static_cast<unsigned long long>(kReadbackHeapBlockBytes / (1024ull * 1024ull)),
                   static_cast<unsigned long long>(kDedicatedThresholdBytes / (1024ull * 1024ull)));
    }
}

void Dx12HeapPool::shutdown() {
    std::lock_guard<std::mutex> lock(m_mutex);
    if (!m_initialized) {
        return;
    }

    size_t leakedAllocs = 0;
    size_t totalHeaps = 0;
    for (auto& bucket : m_buckets) {
        for (auto& entry : bucket) {
            ++totalHeaps;
            if (entry.activeAllocs > 0 || !entry.allocator.isEmpty()) {
                leakedAllocs += entry.activeAllocs;
                dbgLog("[HeapPool] WARN: Heap #%u (type=%d) still has %zu active alloc(s) (%llu bytes used) at shutdown",
                       entry.heapId,
                       static_cast<int>(entry.heapType),
                       entry.activeAllocs,
                       static_cast<unsigned long long>(entry.allocator.usedBytes()));
            }
            entry.heap.Reset();
        }
        bucket.clear();
    }

    dbgLogInfo("[HeapPool] Shutdown (released %zu heap(s), leakedAllocs=%zu, totalPlaced=%llu, totalFallback=%llu)",
               totalHeaps,
               leakedAllocs,
               static_cast<unsigned long long>(m_placedAllocCount),
               static_cast<unsigned long long>(m_fallbackCount));

    m_device = nullptr;
    m_adapter = nullptr;
    m_initialized = false;
    m_activePlacedAllocs = 0;
}

bool Dx12HeapPool::isInitialized() const {
    std::lock_guard<std::mutex> lock(m_mutex);
    return m_initialized;
}

HRESULT Dx12HeapPool::createNewHeapLocked(BucketIndex bucket, D3D12_HEAP_TYPE heapType, HeapEntry*& outEntry) {
    auto& list = m_buckets[bucket];
    if (list.size() >= kMaxHeapsPerType) {
        return S_FALSE;
    }

    const UINT64 blockBytes = blockSizeForBucket(bucket);
    D3D12_HEAP_DESC hd{};
    hd.SizeInBytes = blockBytes;
    hd.Properties.Type = heapType;
    hd.Properties.CPUPageProperty = D3D12_CPU_PAGE_PROPERTY_UNKNOWN;
    hd.Properties.MemoryPoolPreference = D3D12_MEMORY_POOL_UNKNOWN;
    hd.Properties.CreationNodeMask = 1;
    hd.Properties.VisibleNodeMask = 1;
    hd.Alignment = kPlacementAlignment;
    // Strictly ALLOW_ONLY_BUFFERS for D3D12 Heap Tier 1 & Tier 2 compatibility.
    hd.Flags = D3D12_HEAP_FLAG_ALLOW_ONLY_BUFFERS;

    ComPtr<ID3D12Heap> heap;
    static const double sQpcToMs = []() {
        LARGE_INTEGER f{};
        QueryPerformanceFrequency(&f);
        return f.QuadPart > 0 ? 1000.0 / static_cast<double>(f.QuadPart) : 0.0;
    }();
    LARGE_INTEGER qpcStart{}, qpcEnd{};
    QueryPerformanceCounter(&qpcStart);
    HRESULT hr = m_device->CreateHeap(&hd, IID_PPV_ARGS(&heap));
    QueryPerformanceCounter(&qpcEnd);
    const double dtMs = static_cast<double>(qpcEnd.QuadPart - qpcStart.QuadPart) * sQpcToMs;
    if (dtMs >= 1.0) {
        static std::atomic<ULONGLONG> sLastLogMs{0};
        const ULONGLONG nowMs = GetTickCount64();
        ULONGLONG prevMs = sLastLogMs.load(std::memory_order_relaxed);
        if (nowMs - prevMs >= 250 &&
            sLastLogMs.compare_exchange_strong(prevMs, nowMs, std::memory_order_relaxed)) {
            dbgLog("[AllocSlow] CreateHeap dt=%.2fms heapType=%d size=%llu usedPlaced=0",
                   dtMs,
                   static_cast<int>(heapType),
                   static_cast<unsigned long long>(blockBytes));
        }
    }
    if (FAILED(hr) || !heap) {
        dbgLog("[HeapPool] CreateHeap failed for type=%d size=%llu MiB hr=0x%08lX",
               static_cast<int>(heapType),
               static_cast<unsigned long long>(blockBytes / (1024ull * 1024ull)),
               static_cast<unsigned long>(hr));
        return FAILED(hr) ? hr : E_FAIL;
    }

    HeapEntry entry{};
    entry.heapId = m_nextHeapId++;
    if (m_nextHeapId == 0) {
        m_nextHeapId = 1;
    }
    entry.heapType = heapType;
    entry.sizeBytes = blockBytes;
    entry.heap = std::move(heap);
    entry.allocator.reset(blockBytes);
    entry.activeAllocs = 0;
    entry.lastEmptyFrame = 0;

    list.push_back(std::move(entry));
    outEntry = &list.back();
    dbgLogInfo("[HeapPool] Created heap #%u (type=%d, size=%llu MiB, bucketCount=%zu/%zu)",
               outEntry->heapId,
               static_cast<int>(heapType),
               static_cast<unsigned long long>(blockBytes / (1024ull * 1024ull)),
               list.size(),
               kMaxHeapsPerType);
    return S_OK;
}

HRESULT Dx12HeapPool::createPlacedBuffer(const D3D12_HEAP_PROPERTIES& heapProps,
                                         D3D12_HEAP_FLAGS extraFlags,
                                         const D3D12_RESOURCE_DESC& desc,
                                         D3D12_RESOURCE_STATES initialState,
                                         ID3D12Resource** outResource,
                                         PlacedHandle& outHandle,
                                         bool& outUsedPlaced) {
    outHandle = PlacedHandle{};
    outUsedPlaced = false;

    if (!outResource) {
        return E_INVALIDARG;
    }
    *outResource = nullptr;

    std::lock_guard<std::mutex> lock(m_mutex);
    if (!m_initialized || !m_device) {
        ++m_fallbackCount;
        return S_FALSE;
    }

    BucketIndex bucket = kBucketDefault;
    if (desc.Dimension != D3D12_RESOURCE_DIMENSION_BUFFER ||
        !heapTypeToBucket(heapProps.Type, bucket) ||
        desc.Width == 0 ||
        desc.Width >= kDedicatedThresholdBytes ||
        hasIncompatibleFlags(extraFlags)) {
        ++m_fallbackCount;
        return S_FALSE;
    }

    // Query exact GPU allocation size & alignment for this buffer desc.
    D3D12_RESOURCE_ALLOCATION_INFO allocInfo = m_device->GetResourceAllocationInfo(0, 1, &desc);
    if (allocInfo.SizeInBytes == 0 ||
        allocInfo.SizeInBytes >= kDedicatedThresholdBytes ||
        allocInfo.Alignment > kPlacementAlignment) {
        ++m_fallbackCount;
        return S_FALSE;
    }

    const UINT64 reqSize = allocInfo.SizeInBytes;
    const UINT64 reqAlign = (allocInfo.Alignment == 0) ? kPlacementAlignment : allocInfo.Alignment;

    auto& list = m_buckets[bucket];
    HeapEntry* chosenHeap = nullptr;
    UINT64 offset = 0;
    UINT64 alignedSize = 0;

    // 1. Try existing heaps in this bucket.
    for (auto& entry : list) {
        if (entry.allocator.allocate(reqSize, reqAlign, offset, alignedSize)) {
            chosenHeap = &entry;
            break;
        }
    }

    // 2. If none fit, try creating a new heap up to kMaxHeapsPerType.
    if (!chosenHeap) {
        if (list.size() >= kMaxHeapsPerType) {
            ++m_fallbackCount;
            return S_FALSE;
        }
        HeapEntry* newEntry = nullptr;
        HRESULT heapHr = createNewHeapLocked(bucket, heapProps.Type, newEntry);
        if (heapHr != S_OK || !newEntry) {
            ++m_fallbackCount;
            return S_FALSE;
        }
        if (!newEntry->allocator.allocate(reqSize, reqAlign, offset, alignedSize)) {
            ++m_fallbackCount;
            return S_FALSE;
        }
        chosenHeap = newEntry;
    }

    // 3. Create placed resource inside the chosen heap.
    ComPtr<ID3D12Resource> res;
    HRESULT hr = m_device->CreatePlacedResource(
        chosenHeap->heap.Get(),
        offset,
        &desc,
        initialState,
        nullptr,
        IID_PPV_ARGS(&res));

    if (FAILED(hr) || !res) {
        // Immediately return the reserved range so the allocator never leaks.
        chosenHeap->allocator.free(offset, alignedSize);
        dbgLog("[HeapPool] CreatePlacedResource failed (heap=#%u off=%llu size=%llu hr=0x%08lX), falling back",
               chosenHeap->heapId,
               static_cast<unsigned long long>(offset),
               static_cast<unsigned long long>(alignedSize),
               static_cast<unsigned long>(hr));
        ++m_fallbackCount;
        return S_FALSE;
    }

    ++chosenHeap->activeAllocs;
    ++m_placedAllocCount;
    ++m_activePlacedAllocs;

    outHandle.heapId = chosenHeap->heapId;
    outHandle.offset = offset;
    outHandle.size = alignedSize;
    outHandle.heapType = heapProps.Type;
    outUsedPlaced = true;
    *outResource = res.Detach();
    return S_OK;
}

}  // namespace dx12mc::heappool
