#include "dx12_device_internal.h"

namespace dx12mc {

Dx12Surface* gActiveSurface = nullptr;  // P18：当前 active surface（渲染线程单例）

namespace dev {

DeviceContext gCtx;

// P6：延迟销毁（官方 queueForDestroy 语义）。
// P46 fix：待删对象 + 其"必须已完成的 queue fence 值"。
std::vector<PendingDelete> gPendingDeletes;
std::atomic<size_t> gPendingDeleteCount{0};  // relaxed fast-exit count mirroring gPendingDeletes.size()
std::atomic<int> gOpenListCount{0};          // 当前打开（已 begin 未提交）的命令列表数

// P44 诊断：flushPendingDeletes 崩溃定位用。
Dx12Object* volatile gPdDeletingObj = nullptr;  // 当前正在 delete 的对象
volatile long gPdDeletingIndex = -1;            // 其在 gPendingDeletes 中的下标
volatile long gPdDeletingTotal = 0;             // 本次 flush 的待删对象总数
volatile long gPdInProgress = 0;                // flush 重入保护（Interlocked）

// P6 / P45 fix：SRV / sampler 描述符堆槽位复用与互斥量。
std::vector<UINT> gFreeSrvSlots;
std::vector<UINT> gFreeSamplerSlots;
std::mutex gPendingMutex;   // 保护 gPendingDeletes
std::mutex gFreeSlotMutex;  // 保护 gFreeSrvSlots / gFreeSamplerSlots

// P60 / W7-A：O(1) 分区 Buffer 复用池。
std::vector<PooledBuffer> gFreeBuckets[kPoolHeapCount][kPoolUavCount][kPoolSizeClassCount];
size_t gFreeBufferBytes = 0;
std::mutex gFreeBufferMutex;  // 保护 gFreeBuckets / gFreeBufferBytes

std::atomic<size_t> gBaseFreeBufferBytes{kMaxFreeBufferBytesDefault};
std::atomic<size_t> gMaxFreeBufferBytes{kMaxFreeBufferBytesDefault};
std::atomic<UINT64> gPresentedFramesAtomic{0};
heappool::Dx12HeapPool gHeapPool;
ComPtr<IDXGIAdapter3> gAdapter3;  // Cached once at device init; reset after destroyer joins.

// Wave 5B: 后台低优先级销毁与显存预算维护线程状态。
std::mutex gDestroyMutex;
std::condition_variable gDestroyCv;
std::vector<Dx12Object*> gDestroyQueue;
std::vector<ID3D12Heap*> gHeapDestroyQueue;
std::vector<ID3D12Resource*> gResourceDestroyQueue;
std::atomic<bool> gDestroyStop{false};
std::atomic<bool> gMaintTickPending{false};
std::atomic<bool> gPsoFlushPending{false};
std::atomic<bool> gDestroyProfPending{false};
P3ProfSnapshot gP3ProfStaging{};
std::atomic<bool> gP3ProfPending{false};
std::atomic<uint64_t> gMaintTickFrame{0};
std::atomic<double> gLastBeginCmdWaitMs{0.0};
std::mutex gDestroyLifecycleMutex;
std::thread gDestroyThread;

// 描述符堆槽位分配游标。
UINT gNextSrv = 0;
UINT gNextRtv = 0;        // 持久 RTV 槽位（surface backbuffer 用，不随帧清零）
UINT gNextFrameRtv = 0;   // P24：帧级瞬态 RTV 槽位（beginRenderPass/clearColorTexture）
UINT gNextDsv = 0;
UINT gNextSampler = 0;

// Wave 11A / 12C / 1F: Lazy endRenderPass coalescing table.
std::mutex gLazyPassMu;
std::atomic<int> gPendingLazyEndCount{0};
LazyPassSlot gLazyPassSlots[kLazyPassSlotCount]{};
std::unordered_map<CommandContext*, LazyPassState> gLazyPassOverflow;

// Wave 13A: blit SRV cache.
BlitSrvCacheEntry gBlitSrvCache[kDrawHeapSections][kBlitSrvSlotsPerSection]{};
uint64_t gBlitSrvLastFence[kDrawHeapSections]{};
UINT gBlitSrvNextSlot[kDrawHeapSections]{};

LazyPassState* findLazyPassStateLocked(CommandContext* ctx) {
    for (int i = 0; i < kLazyPassSlotCount; ++i) {
        if (gLazyPassSlots[i].ctx == ctx) return &gLazyPassSlots[i].state;
    }
    if (!gLazyPassOverflow.empty()) {
        auto it = gLazyPassOverflow.find(ctx);
        if (it != gLazyPassOverflow.end()) return &it->second;
    }
    return nullptr;
}

LazyPassState& getOrCreateLazyPassStateLocked(CommandContext* ctx) {
    LazyPassSlot* empty = nullptr;
    for (int i = 0; i < kLazyPassSlotCount; ++i) {
        if (gLazyPassSlots[i].ctx == ctx) return gLazyPassSlots[i].state;
        if (!empty && gLazyPassSlots[i].ctx == nullptr) empty = &gLazyPassSlots[i];
    }
    if (empty) {
        empty->ctx = ctx;
        empty->state = LazyPassState{};
        return empty->state;
    }
    return gLazyPassOverflow[ctx];
}

void eraseLazyPassStateLocked(CommandContext* ctx) {
    for (int i = 0; i < kLazyPassSlotCount; ++i) {
        if (gLazyPassSlots[i].ctx == ctx) {
            if (gLazyPassSlots[i].state.pendingEnd) {
                gPendingLazyEndCount.fetch_sub(1, std::memory_order_release);
            }
            gLazyPassSlots[i].ctx = nullptr;
            gLazyPassSlots[i].state = LazyPassState{};
            return;
        }
    }
    if (!gLazyPassOverflow.empty()) {
        auto it = gLazyPassOverflow.find(ctx);
        if (it != gLazyPassOverflow.end()) {
            if (it->second.pendingEnd) {
                gPendingLazyEndCount.fetch_sub(1, std::memory_order_release);
            }
            gLazyPassOverflow.erase(it);
        }
    }
}

void invalidateBlitSrvCacheFor(ID3D12Resource* res) {
    if (!res) return;
    for (UINT sec = 0; sec < kDrawHeapSections; ++sec) {
        for (UINT s = 0; s < kBlitSrvSlotsPerSection; ++s) {
            if (gBlitSrvCache[sec][s].res == res) {
                gBlitSrvCache[sec][s] = BlitSrvCacheEntry{};
            }
        }
    }
}

void resetBlitSrvCache() {
    std::memset(gBlitSrvCache, 0, sizeof(gBlitSrvCache));
    std::memset(gBlitSrvLastFence, 0, sizeof(gBlitSrvLastFence));
    std::memset(gBlitSrvNextSlot, 0, sizeof(gBlitSrvNextSlot));
}

// P45 fix：pending 列表 / free-list 的加锁访问辅助。
size_t pendingDeletesCount() {
    std::lock_guard<std::mutex> lk(gPendingMutex);
    return gPendingDeletes.size();
}
int popFreeSrvSlot() {
    std::lock_guard<std::mutex> lk(gFreeSlotMutex);
    if (gFreeSrvSlots.empty()) return -1;
    int slot = (int)gFreeSrvSlots.back();
    gFreeSrvSlots.pop_back();
    return slot;
}
int popFreeSamplerSlot() {
    std::lock_guard<std::mutex> lk(gFreeSlotMutex);
    if (gFreeSamplerSlots.empty()) return -1;
    int slot = (int)gFreeSamplerSlots.back();
    gFreeSamplerSlots.pop_back();
    return slot;
}
size_t freeSrvSlotCount() {
    std::lock_guard<std::mutex> lk(gFreeSlotMutex);
    return gFreeSrvSlots.size();
}
size_t freeSamplerSlotCount() {
    std::lock_guard<std::mutex> lk(gFreeSlotMutex);
    return gFreeSamplerSlots.size();
}

// 从 free-list 复用或从堆尾分配一个 SRV 槽位；失败填充 err 返回 -1。
int allocSrvSlot(std::string& err) {
    int slot = popFreeSrvSlot();
    if (slot >= 0) return slot;
    // P6 兜底：堆满但存在未 flush 的延迟删除对象且没有打开的命令列表时，
    // 先 flush 一次再重试。注意：flush 内部会取 gFreeSlotMutex，故上面必须先释放锁。
    if (gNextSrv >= kSrvHeapSize && gOpenListCount == 0 && pendingDeletesCount() > 0) {
        flushPendingDeletes(/*force=*/false, /*timeBudgeted=*/true);
        slot = popFreeSrvSlot();
        if (slot >= 0) return slot;
    }
    if (gNextSrv >= kSrvHeapSize) {
        err = "srv heap exhausted (next=" + std::to_string((long long)gNextSrv)
            + " free=" + std::to_string((long long)freeSrvSlotCount())
            + " pending=" + std::to_string((long long)pendingDeletesCount())
            + " openLists=" + std::to_string(gOpenListCount.load()) + ")";
        return -1;
    }
    return (int)gNextSrv++;
}

// 同上，sampler 槽位。
int allocSamplerSlot(std::string& err) {
    int slot = popFreeSamplerSlot();
    if (slot >= 0) return slot;
    if (gNextSampler >= kSamplerHeapSize && gOpenListCount == 0 && pendingDeletesCount() > 0) {
        flushPendingDeletes(/*force=*/false, /*timeBudgeted=*/true);
        slot = popFreeSamplerSlot();
        if (slot >= 0) return slot;
    }
    if (gNextSampler >= kSamplerHeapSize) {
        err = "sampler heap exhausted (next=" + std::to_string((long long)gNextSampler)
            + " free=" + std::to_string((long long)freeSamplerSlotCount())
            + " pending=" + std::to_string((long long)pendingDeletesCount())
            + " openLists=" + std::to_string(gOpenListCount.load()) + ")";
        return -1;
    }
    return (int)gNextSampler++;
}

bool createHeap(ID3D12Device* dev, D3D12_DESCRIPTOR_HEAP_TYPE type,
    UINT count, D3D12_DESCRIPTOR_HEAP_FLAGS flags, ComPtr<ID3D12DescriptorHeap>& out) {
    D3D12_DESCRIPTOR_HEAP_DESC desc{};
    desc.Type = type;
    desc.NumDescriptors = count;
    desc.Flags = flags;
    return SUCCEEDED(dev->CreateDescriptorHeap(&desc, IID_PPV_ARGS(&out)));
}

}  // namespace dev
}  // namespace dx12mc
