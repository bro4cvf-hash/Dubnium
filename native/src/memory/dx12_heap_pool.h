#pragma once

// 禁用 Windows min/max 宏，避免与 std::max/std::min 冲突（须在任何
// windows.h/d3d12.h 之前定义）。
#ifndef NOMINMAX
#define NOMINMAX
#endif

// dx12-mc 原生 D3D12 层（C++）
// Agent W2-B: ALLOW_ONLY_BUFFERS Placed-Resource Heap Pool + Live VRAM Budget Monitor.
//
// 设计要点：
//   1. 所有池化堆严格使用 D3D12_HEAP_FLAG_ALLOW_ONLY_BUFFERS，永不混放纹理与缓冲区，
//      兼容 D3D12 Resource Heap Tier 1 与 Tier 2。
//   2. 按 D3D12_HEAP_TYPE（DEFAULT / UPLOAD / READBACK）分桶管理；
//      DEFAULT / UPLOAD 单堆 64 MiB，READBACK 单堆 16 MiB。
//   3. 尺寸 >= 8 MiB（kDedicatedThresholdBytes）或对应堆类型已达上限（16 个）时，
//      createPlacedBuffer 返回 S_FALSE 且 outUsedPlaced = false，调用方无损回退到
//      CreateCommittedResource，避免内部碎片。
//   4. SubAllocator 是与 COM 解耦的纯 free-list 子分配器，严格按 64 KiB 对齐，
//      best-fit 分配，释放时立即合并左右相邻空闲块，便于单元测试。
//   5. VramPressure / queryVramBudget 提供基于 IDXGIAdapter3 的实时显存预算监控。

#include <d3d12.h>
#include <dxgi1_4.h>
#include <wrl/client.h>

#include <array>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace dx12mc::heappool {

using Microsoft::WRL::ComPtr;

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------
inline constexpr UINT64 kPlacementAlignment      = D3D12_DEFAULT_RESOURCE_PLACEMENT_ALIGNMENT; // 65536 (64 KiB)
inline constexpr UINT64 kDefaultHeapBlockBytes   = 64ull * 1024ull * 1024ull; // 64 MiB
inline constexpr UINT64 kUploadHeapBlockBytes    = 64ull * 1024ull * 1024ull; // 64 MiB
inline constexpr UINT64 kReadbackHeapBlockBytes  = 16ull * 1024ull * 1024ull; // 16 MiB
inline constexpr UINT64 kDedicatedThresholdBytes = 8ull * 1024ull * 1024ull;  // 8 MiB
inline constexpr size_t kMaxHeapsPerType         = 16;

// ---------------------------------------------------------------------------
// Pure Free-List Sub-Allocator (decoupled from COM for unit testing)
// ---------------------------------------------------------------------------
class SubAllocator {
public:
    struct FreeBlock {
        UINT64 offset = 0;
        UINT64 size   = 0;
    };

    SubAllocator() = default;
    explicit SubAllocator(UINT64 totalSize);

    // Resets allocator state to a single free block [0, totalSize).
    void reset(UINT64 totalSize);

    // Best-fit allocation with alignment >= kPlacementAlignment (power of two).
    // Returns true and writes outOffset/outAlignedSize on success; leaves state
    // unchanged and returns false on invalid input, overflow, or OOM.
    bool allocate(UINT64 size, UINT64 alignment, UINT64& outOffset, UINT64& outAlignedSize);

    // Returns [offset, offset + size) to the sorted free list and immediately
    // coalesces adjacent left and/or right free blocks.
    // Returns false (without corrupting state) if bounds are invalid or overlap
    // an existing free block.
    bool free(UINT64 offset, UINT64 size);

    bool isEmpty() const { return m_usedBytes == 0; }
    UINT64 totalSize() const { return m_totalSize; }
    UINT64 usedBytes() const { return m_usedBytes; }
    UINT64 largestFreeBlock() const;
    size_t freeBlockCount() const { return m_freeList.size(); }
    const std::vector<FreeBlock>& freeList() const { return m_freeList; }

private:
    UINT64 m_totalSize = 0;
    UINT64 m_usedBytes = 0;
    std::vector<FreeBlock> m_freeList; // sorted ascending by offset, non-overlapping, coalesced
};

// ---------------------------------------------------------------------------
// Live Placed-Resource Handle & Pool
// ---------------------------------------------------------------------------
struct PlacedHandle {
    uint32_t heapId = 0;
    UINT64 offset   = 0;
    UINT64 size     = 0;
    D3D12_HEAP_TYPE heapType = D3D12_HEAP_TYPE_DEFAULT;

    bool valid() const { return heapId != 0 && size != 0; }
};

struct PoolStats {
    size_t heapCount[3]{};       // DEFAULT, UPLOAD, READBACK
    uint64_t totalHeapBytes[3]{};
    uint64_t usedBytes[3]{};
    uint64_t placedAllocCount = 0;
    uint64_t fallbackCount    = 0;
    uint64_t activePlacedAllocs = 0;
};

class Dx12HeapPool {
public:
    Dx12HeapPool() = default;
    ~Dx12HeapPool();

    Dx12HeapPool(const Dx12HeapPool&) = delete;
    Dx12HeapPool& operator=(const Dx12HeapPool&) = delete;

    // Initializes the pool for a D3D12 device. Safe to call after shutdown().
    void init(ID3D12Device* device,
              IDXGIAdapter* adapter,
              bool isUma,
              uint64_t dedicatedVramBytes,
              D3D12_RESOURCE_HEAP_TIER heapTier);

    // Releases all ID3D12Heap objects and logs if any sub-allocations were leaked.
    void shutdown();

    bool isInitialized() const;

    // Attempts to create a placed buffer inside an ALLOW_ONLY_BUFFERS heap.
    // Returns:
    //   - S_OK with outUsedPlaced = true and valid outHandle when placed succeeded.
    //   - S_FALSE with outUsedPlaced = false when caller should fall back to
    //     CreateCommittedResource (e.g., >= 8 MiB, non-buffer, unsupported flags,
    //     heap cap reached, alignment > 64 KiB, or CreatePlacedResource failure).
    //   - E_INVALIDARG if outResource is null.
    HRESULT createPlacedBuffer(const D3D12_HEAP_PROPERTIES& heapProps,
                               D3D12_HEAP_FLAGS extraFlags,
                               const D3D12_RESOURCE_DESC& desc,
                               D3D12_RESOURCE_STATES initialState,
                               ID3D12Resource** outResource,
                               PlacedHandle& outHandle,
                               bool& outUsedPlaced);

    // Returns a placed sub-allocation to its owning heap's SubAllocator.
    // IMPORTANT: Caller MUST only invoke this after the GPU fence clears
    // (e.g., inside flushPendingDeletes).
    void releasePlacedAllocation(const PlacedHandle& handle, uint64_t currentFrame);

    // Drops completely empty heaps where aggressive || (currentFrame - lastEmptyFrame >= minIdleFrames).
    // Returns the number of heaps released (and optionally total bytes freed).
    size_t trimEmptyHeaps(uint64_t currentFrame,
                          uint64_t minIdleFrames,
                          bool aggressive = false,
                          uint64_t* outBytesFreed = nullptr);

    // Detaches empty heaps into outHeapsToRelease so the caller can call Release()
    // off the render thread. Caller owns the returned ID3D12Heap* pointers.
    size_t trimEmptyHeapsDeferred(uint64_t currentFrame,
                                  uint64_t minIdleFrames,
                                  bool aggressive,
                                  std::vector<ID3D12Heap*>& outHeapsToRelease,
                                  uint64_t* outBytesFreed = nullptr);

    PoolStats getStats() const;

private:
    enum BucketIndex : size_t {
        kBucketDefault  = 0,
        kBucketUpload   = 1,
        kBucketReadback = 2,
        kBucketCount    = 3,
    };

    struct HeapEntry {
        uint32_t heapId = 0;
        D3D12_HEAP_TYPE heapType = D3D12_HEAP_TYPE_DEFAULT;
        UINT64 sizeBytes = 0;
        ComPtr<ID3D12Heap> heap;
        SubAllocator allocator;
        size_t activeAllocs = 0;
        uint64_t lastEmptyFrame = 0;
    };

    static bool heapTypeToBucket(D3D12_HEAP_TYPE type, BucketIndex& outBucket);
    static UINT64 blockSizeForBucket(BucketIndex bucket);
    static bool hasIncompatibleFlags(D3D12_HEAP_FLAGS flags);

    HRESULT createNewHeapLocked(BucketIndex bucket, D3D12_HEAP_TYPE heapType, HeapEntry*& outEntry);

    mutable std::mutex m_mutex;
    bool m_initialized = false;
    ID3D12Device* m_device = nullptr;   // non-owning (owned by DeviceContext)
    IDXGIAdapter* m_adapter = nullptr;  // non-owning (owned by DeviceContext)
    bool m_isUma = false;
    uint64_t m_dedicatedVramBytes = 0;
    D3D12_RESOURCE_HEAP_TIER m_heapTier = D3D12_RESOURCE_HEAP_TIER_1;

    uint32_t m_nextHeapId = 1;
    std::array<std::vector<HeapEntry>, kBucketCount> m_buckets;

    uint64_t m_placedAllocCount = 0;
    uint64_t m_fallbackCount = 0;
    uint64_t m_activePlacedAllocs = 0;
};

// ---------------------------------------------------------------------------
// Live VRAM Budget Monitor
// ---------------------------------------------------------------------------
enum class VramPressure : uint8_t {
    Normal   = 0, // usageRatio < 0.75 (or budget == 0)
    Pressure = 1, // 0.75 <= usageRatio < 0.90
    Critical = 2, // usageRatio >= 0.90
};

struct VramBudgetSnapshot {
    uint64_t budgetBytes       = 0;
    uint64_t currentUsageBytes = 0;
    double usageRatio          = 0.0;
    VramPressure pressure      = VramPressure::Normal;
    bool supported             = false;
};

// Pure helpers (unit-testable without a GPU/adapter).
VramPressure classifyVramPressure(uint64_t currentUsage, uint64_t budget);
size_t recommendedFreeBufferCapBytes(size_t baseCapBytes, VramPressure pressure);
size_t recommendedAdaptiveFreeBufferCapBytes(size_t baseCapBytes,
                                             size_t maxCapBytes,
                                             const VramBudgetSnapshot& snap);

// Queries IDXGIAdapter3::QueryVideoMemoryInfo for DXGI_MEMORY_SEGMENT_GROUP_LOCAL.
// Handles unsupported or null adapters gracefully (supported = false).
VramBudgetSnapshot queryVramBudget(IDXGIAdapter* adapter, bool isUma = false);
// Cached variant that avoids per-call QueryInterface(IDXGIAdapter3).
VramBudgetSnapshot queryVramBudgetCached(IDXGIAdapter3* adapter3);

// ---------------------------------------------------------------------------
// Pure Self-Test Entry Point (callable from dx12_bench.exe --wave=unit)
// ---------------------------------------------------------------------------
bool selfTest(std::string* outError = nullptr);

} // namespace dx12mc::heappool
