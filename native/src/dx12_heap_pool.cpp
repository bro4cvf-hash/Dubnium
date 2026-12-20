#include "dx12_heap_pool.h"
#include "dx12_device.h"

#include <algorithm>
#include <cassert>
#include <limits>
#include <sstream>

namespace dx12mc::heappool {

namespace {

inline bool isPowerOfTwo(UINT64 v) {
    return v != 0 && (v & (v - 1)) == 0;
}

inline bool alignUpChecked(UINT64 value, UINT64 alignment, UINT64& outAligned) {
    if (!isPowerOfTwo(alignment)) {
        return false;
    }
    const UINT64 mask = alignment - 1;
    if (value > (std::numeric_limits<UINT64>::max)() - mask) {
        return false;
    }
    outAligned = (value + mask) & ~mask;
    return true;
}

inline bool addChecked(UINT64 a, UINT64 b, UINT64& outSum) {
    if (a > (std::numeric_limits<UINT64>::max)() - b) {
        return false;
    }
    outSum = a + b;
    return true;
}

inline bool setErr(std::string* outError, const std::string& msg) {
    if (outError) {
        *outError = msg;
    }
    return false;
}

} // namespace

// ===========================================================================
// SubAllocator
// ===========================================================================

SubAllocator::SubAllocator(UINT64 totalSize) {
    reset(totalSize);
}

void SubAllocator::reset(UINT64 totalSize) {
    m_totalSize = totalSize;
    m_usedBytes = 0;
    m_freeList.clear();
    if (totalSize > 0) {
        m_freeList.push_back(FreeBlock{0, totalSize});
    }
}

bool SubAllocator::allocate(UINT64 size, UINT64 alignment, UINT64& outOffset, UINT64& outAlignedSize) {
    if (size == 0 || m_totalSize == 0) {
        return false;
    }

    if (alignment != 0 && !isPowerOfTwo(alignment)) {
        return false;
    }
    const UINT64 effectiveAlign = (alignment < kPlacementAlignment) ? kPlacementAlignment : alignment;

    UINT64 alignedSize = 0;
    if (!alignUpChecked(size, kPlacementAlignment, alignedSize)) {
        return false;
    }
    if (alignedSize == 0 || alignedSize > m_totalSize) {
        return false;
    }

    // Best-fit search over sorted free blocks.
    size_t bestIdx = m_freeList.size();
    UINT64 bestWaste = (std::numeric_limits<UINT64>::max)();
    UINT64 bestAlignedOffset = 0;

    for (size_t i = 0; i < m_freeList.size(); ++i) {
        const FreeBlock& blk = m_freeList[i];
        if (blk.size < alignedSize) {
            continue;
        }
        UINT64 alignedOffset = 0;
        if (!alignUpChecked(blk.offset, effectiveAlign, alignedOffset)) {
            continue;
        }
        if (alignedOffset < blk.offset) {
            continue;
        }
        const UINT64 pad = alignedOffset - blk.offset;
        if (pad >= blk.size) {
            continue;
        }
        UINT64 end = 0;
        if (!addChecked(alignedOffset, alignedSize, end)) {
            continue;
        }
        UINT64 blkEnd = 0;
        if (!addChecked(blk.offset, blk.size, blkEnd) || end > blkEnd) {
            continue;
        }
        const UINT64 waste = blk.size - alignedSize;
        if (waste < bestWaste) {
            bestWaste = waste;
            bestIdx = i;
            bestAlignedOffset = alignedOffset;
            if (waste == 0) {
                break; // exact fit
            }
        }
    }

    if (bestIdx == m_freeList.size()) {
        return false;
    }

    const FreeBlock chosen = m_freeList[bestIdx];
    const UINT64 pad = bestAlignedOffset - chosen.offset;
    const UINT64 tailOffset = bestAlignedOffset + alignedSize;
    const UINT64 tailSize = (chosen.offset + chosen.size) - tailOffset;

    if (pad == 0 && tailSize == 0) {
        m_freeList.erase(m_freeList.begin() + static_cast<ptrdiff_t>(bestIdx));
    } else if (pad == 0 && tailSize > 0) {
        m_freeList[bestIdx] = FreeBlock{tailOffset, tailSize};
    } else if (pad > 0 && tailSize == 0) {
        m_freeList[bestIdx] = FreeBlock{chosen.offset, pad};
    } else {
        m_freeList[bestIdx] = FreeBlock{chosen.offset, pad};
        m_freeList.insert(m_freeList.begin() + static_cast<ptrdiff_t>(bestIdx + 1),
                          FreeBlock{tailOffset, tailSize});
    }

    m_usedBytes += alignedSize;
    outOffset = bestAlignedOffset;
    outAlignedSize = alignedSize;
    return true;
}

bool SubAllocator::free(UINT64 offset, UINT64 size) {
    if (size == 0) {
        return false;
    }
    UINT64 end = 0;
    if (!addChecked(offset, size, end) || end > m_totalSize) {
        assert(false && "SubAllocator::free out of bounds");
        return false;
    }
    if (size > m_usedBytes) {
        assert(false && "SubAllocator::free exceeds usedBytes");
        return false;
    }

    // Find first block with blk.offset >= offset (keeps list sorted).
    auto it = std::lower_bound(
        m_freeList.begin(), m_freeList.end(), offset,
        [](const FreeBlock& blk, UINT64 val) { return blk.offset < val; });

    // Validate non-overlap with left neighbor.
    if (it != m_freeList.begin()) {
        const FreeBlock& left = *(it - 1);
        UINT64 leftEnd = 0;
        if (!addChecked(left.offset, left.size, leftEnd) || leftEnd > offset) {
            assert(false && "SubAllocator::free overlaps left free block");
            return false;
        }
    }

    // Validate non-overlap with right neighbor.
    if (it != m_freeList.end()) {
        if (end > it->offset) {
            assert(false && "SubAllocator::free overlaps right free block");
            return false;
        }
    }

    // Check immediate adjacency with left and/or right free blocks and coalesce.
    const bool mergeLeft = (it != m_freeList.begin()) &&
                           (((it - 1)->offset + (it - 1)->size) == offset);
    const bool mergeRight = (it != m_freeList.end()) &&
                            (end == it->offset);

    if (mergeLeft && mergeRight) {
        auto leftIt = it - 1;
        leftIt->size += size + it->size;
        m_freeList.erase(it);
    } else if (mergeLeft) {
        (it - 1)->size += size;
    } else if (mergeRight) {
        it->offset = offset;
        it->size += size;
    } else {
        m_freeList.insert(it, FreeBlock{offset, size});
    }

    m_usedBytes -= size;
    return true;
}

UINT64 SubAllocator::largestFreeBlock() const {
    UINT64 largest = 0;
    for (const FreeBlock& blk : m_freeList) {
        if (blk.size > largest) {
            largest = blk.size;
        }
    }
    return largest;
}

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
    HRESULT hr = m_device->CreateHeap(&hd, IID_PPV_ARGS(&heap));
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

// ===========================================================================
// Pure Self-Test
// ===========================================================================

bool selfTest(std::string* outError) {
    // 1. 64 KiB alignment and basic allocation.
    constexpr UINT64 kOneMiB = 1024ull * 1024ull;
    SubAllocator alloc(4ull * kOneMiB);
    if (!alloc.isEmpty() || alloc.freeBlockCount() != 1 || alloc.largestFreeBlock() != 4ull * kOneMiB) {
        return setErr(outError, "initial state mismatch");
    }

    UINT64 o1 = 0, s1 = 0;
    if (!alloc.allocate(1, 1, o1, s1) || o1 != 0 || s1 != kPlacementAlignment) {
        return setErr(outError, "1-byte alloc should round up to 64 KiB at offset 0");
    }
    UINT64 o2 = 0, s2 = 0;
    if (!alloc.allocate(kPlacementAlignment + 1, 256, o2, s2) ||
        o2 != kPlacementAlignment || s2 != 2 * kPlacementAlignment) {
        return setErr(outError, "unaligned size alloc mismatch");
    }
    UINT64 o3 = 0, s3 = 0;
    if (!alloc.allocate(kOneMiB, 128ull * 1024ull, o3, s3) ||
        (o3 % (128ull * 1024ull)) != 0 || s3 != kOneMiB) {
        return setErr(outError, "128 KiB alignment request failed");
    }

    // 2. Zero-size and overflow guards (must not corrupt state).
    const UINT64 usedBefore = alloc.usedBytes();
    const size_t blocksBefore = alloc.freeBlockCount();
    UINT64 ox = 0, sx = 0;
    if (alloc.allocate(0, kPlacementAlignment, ox, sx)) {
        return setErr(outError, "zero-size alloc should fail");
    }
    if (alloc.allocate((std::numeric_limits<UINT64>::max)(), kPlacementAlignment, ox, sx)) {
        return setErr(outError, "overflow-size alloc should fail");
    }
    if (alloc.allocate(kPlacementAlignment, 12345, ox, sx)) {
        return setErr(outError, "non-power-of-two alignment should fail");
    }
    if (alloc.allocate(10ull * kOneMiB, kPlacementAlignment, ox, sx)) {
        return setErr(outError, "oversized OOM alloc should fail");
    }
    if (alloc.usedBytes() != usedBefore || alloc.freeBlockCount() != blocksBefore) {
        return setErr(outError, "failed allocs corrupted allocator state");
    }

    // 3. Free + left/right/middle coalescing back to 1 full block.
    if (!alloc.free(o2, s2)) {
        return setErr(outError, "free(o2) failed");
    }
    if (!alloc.free(o3, s3)) {
        return setErr(outError, "free(o3) failed");
    }
    if (!alloc.free(o1, s1)) {
        return setErr(outError, "free(o1) failed");
    }
    if (!alloc.isEmpty() || alloc.freeBlockCount() != 1 || alloc.largestFreeBlock() != 4ull * kOneMiB) {
        std::ostringstream oss;
        oss << "coalesce failed: used=" << alloc.usedBytes()
            << " blocks=" << alloc.freeBlockCount()
            << " largest=" << alloc.largestFreeBlock();
        return setErr(outError, oss.str());
    }

    // 4. Best-fit selection.
    // Layout: [A: 512K][B: 128K][C: 256K][D: 128K][E: rest]
    UINT64 a = 0, sa = 0, b = 0, sb = 0, c = 0, sc = 0, d = 0, sd = 0, e = 0, se = 0;
    const UINT64 k512 = 512ull * 1024ull;
    const UINT64 k256 = 256ull * 1024ull;
    const UINT64 k128 = 128ull * 1024ull;
    if (!alloc.allocate(k512, kPlacementAlignment, a, sa) ||
        !alloc.allocate(k128, kPlacementAlignment, b, sb) ||
        !alloc.allocate(k256, kPlacementAlignment, c, sc) ||
        !alloc.allocate(k128, kPlacementAlignment, d, sd) ||
        !alloc.allocate(kOneMiB, kPlacementAlignment, e, se)) {
        return setErr(outError, "best-fit setup alloc failed");
    }
    // Create two holes: A (512K) and C (256K).
    if (!alloc.free(a, sa) || !alloc.free(c, sc)) {
        return setErr(outError, "best-fit hole creation failed");
    }
    // Requesting 256K should choose exact-fit C instead of A.
    UINT64 fit = 0, sfit = 0;
    if (!alloc.allocate(k256, kPlacementAlignment, fit, sfit) || fit != c || sfit != k256) {
        return setErr(outError, "best-fit did not choose exact-fit hole C");
    }
    // Clean up and verify full middle coalesce.
    if (!alloc.free(b, sb) || !alloc.free(fit, sfit) || !alloc.free(d, sd) || !alloc.free(e, se)) {
        return setErr(outError, "best-fit cleanup free failed");
    }
    if (!alloc.isEmpty() || alloc.freeBlockCount() != 1) {
        return setErr(outError, "best-fit cleanup did not coalesce to 1 block");
    }

    // 5. VRAM pressure classification thresholds.
    if (classifyVramPressure(100, 0) != VramPressure::Normal) {
        return setErr(outError, "budget=0 should classify as Normal");
    }
    if (classifyVramPressure(740, 1000) != VramPressure::Normal) {
        return setErr(outError, "74% should classify as Normal");
    }
    if (classifyVramPressure(750, 1000) != VramPressure::Pressure) {
        return setErr(outError, "75% should classify as Pressure");
    }
    if (classifyVramPressure(899, 1000) != VramPressure::Pressure) {
        return setErr(outError, "89.9% should classify as Pressure");
    }
    if (classifyVramPressure(900, 1000) != VramPressure::Critical) {
        return setErr(outError, "90% should classify as Critical");
    }

    // 6. recommendedFreeBufferCapBytes.
    constexpr size_t kBaseCap = 128ull * 1024ull * 1024ull;
    if (recommendedFreeBufferCapBytes(kBaseCap, VramPressure::Normal) != kBaseCap ||
        recommendedFreeBufferCapBytes(kBaseCap, VramPressure::Pressure) != kBaseCap / 2 ||
        recommendedFreeBufferCapBytes(kBaseCap, VramPressure::Critical) != 0) {
        return setErr(outError, "recommendedFreeBufferCapBytes mismatch");
    }

    return true;
}

} // namespace dx12mc::heappool
