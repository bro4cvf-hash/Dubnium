#pragma once
// CommandContext, RtvDsvKey, inline state/barrier helpers, and encoder lifecycle API.
// Included via dx12_device.h umbrella header.

namespace dx12mc {

// ---------------------------------------------------------------------------
// 命令层（P3）：CommandContext 对应官方 VulkanCommandEncoder。
// 官方用 timeline semaphore + 双 command pool（MAX_SUBMITS_IN_FLIGHT=2）；
// D3D12 用 ID3D12Fence（timeline 语义）+ 三 command allocator 一一对应：
//   signalSemaphore(idx)      -> queue->Signal(fence, idx)
//   awaitSubmitCompletion(idx)-> fence->GetCompletedValue()/SetEventOnCompletion
//   currentCommandPool().reset-> allocators[fenceValue % 3]->Reset()
// 三 ring：帧 N 用 index (N-1)%3，帧 N+3 复用同一 index 时 submit 已等 N 完成。
// （双 ring + 等 value-2 会差一帧：帧 N+2 复用帧 N 的 allocator 但只等了 N-1。）
// ---------------------------------------------------------------------------
struct Dx12Pipeline;  // forward，CommandContext 持有其裸指针
struct Dx12Surface;   // forward，submitCommandListSlot / async renderer 使用

// P64：帧级瞬态 RTV/DSV 缓存键。(资源指针, mip) 唯一决定视图内容（见 makeRtvDesc）。
struct RtvDsvKey {
    ID3D12Resource* resource;
    UINT mip;
    bool operator==(const RtvDsvKey& o) const {
        return resource == o.resource && mip == o.mip;
    }
};
struct RtvDsvKeyHash {
    size_t operator()(const RtvDsvKey& k) const {
        return std::hash<void*>()((void*)k.resource)
            ^ (std::hash<UINT>()(k.mip) * 0x9E3779B97F4A7C15ULL);
    }
};

static constexpr UINT kCommandRingSize = 4;
static constexpr UINT kMaxCommandRing = 16;

struct CommandContext {
    // Default kCommandRingSize (4) ring; frame-gen/present contexts submit
    // up to 6 times per real frame (capture + up to 5 generated frames) and
    // allocate a deeper ring up to kMaxCommandRing.
    UINT ringSize = kCommandRingSize;
    ComPtr<ID3D12CommandAllocator> allocators[kMaxCommandRing];   // 四帧飞行（匹配 kDrawHeapSections / kSurfaceBufferCount）
    // P55：command list 与 allocator 一一对应同一槽位，改为 kCommandRingSize 路 ring
    // 主线程录制帧 N 时用的是与帧 N-kCommandRingSize 相同的槽位，只需等该槽位的 fence。
    ComPtr<ID3D12GraphicsCommandList> commandLists[kMaxCommandRing];
    ComPtr<ID3D12GraphicsCommandList6> commandLists6[kMaxCommandRing];
    ComPtr<ID3D12Fence> fence;
    UINT64 fenceValue = 0;              // 最近一次 Signal 的值（从 1 开始递增）
    HANDLE fenceEvent = nullptr;        // SetEventOnCompletion 用
    int listOpen = 0;                   // command list 是否已 begin
    int inRenderPass = 0;               // 渲染 pass 是否打开

    // P55：本帧使用的 ring 槽位（begin 时按 fenceValue % ringSize 固定，submit 时据此记录 fence）。
    UINT currentListSlot = 0;
    // P55：各槽位最后一次提交的 per-list fence 值。begin 时等本槽位的值，
    // 保证该槽位的 list/allocator 不再被 GPU 引用后再 Reset。
    UINT64 slotFence[kMaxCommandRing] = {};
    // Single-signal optimization: queueFence value corresponding to slotFence[i],
    // so beginCommandList / destroyCommandEncoder can wait on gCtx.queueFence
    // directly without issuing a second queue->Signal(ctx->fence, ...).
    UINT64 slotQueueFence[kMaxCommandRing] = {};
    // P55：指向 commandLists[currentListSlot] 的裸指针，供全部录制调用点直接使用
    // （保持原有 `ctx->commandList->Foo()` 写法不变）。由 beginCommandListWithWait 指向当前槽位。
    ID3D12GraphicsCommandList* commandList = nullptr;
    ID3D12GraphicsCommandList6* commandList6 = nullptr;

    // P11：当前渲染 pass 的活跃附件。endRenderPass 必须把它们从
    // RENDER_TARGET/DEPTH_WRITE 显式回切 COMMON——这两种状态属"非可提升状态"，
    // 命令列表执行完成时【不会】隐式 decay 回 COMMON（只有 COPY_SOURCE/
    // COPY_DEST/UAV 等可提升状态才 decay）。若省略回切，下一 command list 的
    // barrier 按 COMMON 写 Before 状态会与资源实际状态错配（每帧验证 ERROR →
    // GPU 状态错乱 → TDR 冻结：游戏挂死，启动器同 GPU 渲染也卡死）。
    std::vector<Dx12Object*> activeColorTargets;
    // P17：标记每个 color target 在本 command list 中是否被 draw 写入过
    std::vector<bool> activeColorTargetsTouched;
    // P17：整个 command list 是否有过任何 draw 写入（endRenderPass 后仍有效，供 blitSurface 判断）
    bool colorTargetsWritten = false;
    Dx12Object* activeDepthTarget = nullptr;

    // P6：本帧 drawHeap 瞬时描述符分配（ring：fenceValue%2 交替两个半区；
    // 帧 N+2 重写帧 N 半区时 submit 已等 N 完成，故 x2 足够）
    UINT drawHeapSlotBase = 0;
    UINT nextDrawSlot = 0;
    // Track whether gCtx.drawHeap is currently bound on commandList to avoid
    // redundant SetDescriptorHeaps switches across GPU-native engines.
    bool drawHeapBound = false;

    // P33 async：记录上一次 submitCommandList 写入的 queue fence 值。
    // beginCommandListWithWait 据此等待 GPU 完成上一帧后再 Reset allocator，
    // 避免异步线程并发提交时的 use-after-free（ACCESS_VIOLATION 根因）。
    // 初始值 0 表示"无需等待"（首帧或 createBuffer 一次性路径）。
    UINT64 lastSubmitQueueFence = 0;

    // P40：记录上一帧 submit 时写入的 per-command-list fence 值。
    // beginCommandListWithWait 等待此 fence 完成，确保 GPU 已实际执行完
    // 引用该 allocator 的所有命令，再 Reset allocator——这是避免 hang 的关键。
    // 与 lastSubmitQueueFence 的区别：queue fence 仅表示命令已入队，
    // per-command-list fence 表示 GPU 已完成执行。
    UINT64 prevFenceValue = 0;

    // 本 command list 内已过渡的资源状态（资源指针 -> 当前 D3D12 状态）。
    // 初始态 = 资源创建时的状态（texture=COMMON，buffer=initialStateFor）。
    // beginCommandList 清空：因为 submit 同步等待完成，上一 command list
    // 执行结束后所有提升状态已隐式 decay 回 COMMON，故每个新 list 一切资源
    // 都从初始态开始。绝不在 list 内显式回退 COMMON（D3D12 禁止）。
    std::unordered_map<ID3D12Resource*, D3D12_RESOURCE_STATES> resourceState;

    // Wave 3A: zero-hash 64-slot direct-mapped resource state cache.
    struct StateCacheSlot {
        ID3D12Resource* res = nullptr;
        D3D12_RESOURCE_STATES state = D3D12_RESOURCE_STATE_COMMON;
    };
    static constexpr UINT kStateCacheSize = 64;
    StateCacheSlot stateCache[kStateCacheSize] = {};

    // Wave 3A: persistent mapped ExecuteIndirect argument ring (UPLOAD heap, GENERIC_READ).
    static constexpr UINT kIndirectRingCapacity = 16384; // draws per slot (320 KB each)
    ComPtr<ID3D12Resource> indirectRing[kCommandRingSize];
    D3D12_DRAW_INDEXED_ARGUMENTS* indirectRingPtr[kCommandRingSize] = {};
    UINT indirectRingCursor = 0;

    // Wave 4A: persistent mapped ExecuteIndirect+CBV argument ring (UPLOAD heap, GENERIC_READ).
    struct IndirectCbvDrawArgs {
        D3D12_GPU_VIRTUAL_ADDRESS cbv;
        D3D12_DRAW_INDEXED_ARGUMENTS draw;
        UINT32 _pad;
    };
    static_assert(sizeof(IndirectCbvDrawArgs) == 32, "IndirectCbvDrawArgs must be 32 bytes");
    static constexpr UINT kIndirectCbvRingCapacity = 8192; // 256 KB per slot
    ComPtr<ID3D12Resource> indirectCbvRing[kCommandRingSize];
    IndirectCbvDrawArgs* indirectCbvRingPtr[kCommandRingSize] = {};
    UINT indirectCbvRingCursor = 0;

    // Per-slot 256B-aligned upload scratch arena for non-aligned copyBufferToTexture.
    ComPtr<ID3D12Resource> scratchUploadSlab[kCommandRingSize];
    UINT8* scratchUploadPtr[kCommandRingSize] = {};
    UINT64 scratchUploadSize[kCommandRingSize] = {};
    UINT64 scratchUploadCursor[kCommandRingSize] = {};
    std::vector<ComPtr<ID3D12Resource>> scratchUploadRetired[kCommandRingSize];
    // Per-slot 512B/256B-aligned DEFAULT scratch buffer for unaligned copyTextureToBuffer.
    ComPtr<ID3D12Resource> scratchReadbackSlab[kCommandRingSize];
    UINT64 scratchReadbackSize[kCommandRingSize] = {};
    UINT64 scratchReadbackCursor[kCommandRingSize] = {};

    // P6：当前绑定的管线，用于 setVertexBuffer 查找修正 stride
    Dx12Pipeline* currentPipeline = nullptr;

    // P64：setPipeline 快速路径。同一命令列表内以相同 PSO 重复调用时，root signature /
    // PSO / topology 均未变，可跳过 3 次驱动调用。ExecuteBundle 后置空（bundle 内设置的
    // PSO 不回滚到父列表，父列表状态可能已变）。
    ID3D12PipelineState* cachedPso = nullptr;

    // Wave 2B: redundant command-list state caches (invalidated by beginCommandListWithWait,
    // ExecuteBundle, and root signature change in setPipeline).
    D3D12_VERTEX_BUFFER_VIEW vbCache[16] = {};
    bool vbCacheValid[16] = {};
    D3D12_INDEX_BUFFER_VIEW ibCache = {};
    bool ibCacheValid = false;
    D3D12_RECT scissorCache = {};
    bool scissorCacheValid = false;
    D3D12_VIEWPORT viewportCache = {};
    bool viewportCacheValid = false;
    D3D12_PRIMITIVE_TOPOLOGY topologyCache = D3D_PRIMITIVE_TOPOLOGY_UNDEFINED;
    bool topologyCacheValid = false;
    // Cached OMSetRenderTargets binding (reset via invalidateCommandStateCaches).
    D3D12_CPU_DESCRIPTOR_HANDLE omRtvCache[8] = {};
    UINT omRtvCountCache = 0;
    D3D12_CPU_DESCRIPTOR_HANDLE omDsvCache = {};
    bool omHasDsvCache = false;
    bool omTargetsCacheValid = false;
    D3D12_GPU_VIRTUAL_ADDRESS rootCbvCache[16] = {};
    bool rootCbvCacheValid[16] = {};
    bool srvTableCacheValid = false;
    UINT srvTableRootIndex = UINT_MAX;
    D3D12_GPU_DESCRIPTOR_HANDLE srvTableGpuHandle{};
    UINT srvCacheCount = 0;
    uint64_t srvCacheCpuPtrs[16] = {};

    // P64：帧级瞬态 RTV/DSV 描述符缓存。beginRenderPass/clear* 在本命令列表内对同一
    // (资源, mip) 只创建一次视图；此前每次调用都 CreateRenderTargetView/
    // CreateDepthStencilView（数百次/帧的驱动调用）。beginCommandList 清空
    // （gNextFrameRtv/gNextDsv 同点清零，句柄随之失效）。
    std::unordered_map<RtvDsvKey, D3D12_CPU_DESCRIPTOR_HANDLE, RtvDsvKeyHash> rtvCache;
    std::unordered_map<RtvDsvKey, D3D12_CPU_DESCRIPTOR_HANDLE, RtvDsvKeyHash> dsvCache;

    struct CmdTraceEntry {
        const char* op;
        uint64_t a;
        uint32_t b;
        uint32_t c;
    };
    static constexpr UINT kCmdTraceSize = 64;
    CmdTraceEntry cmdTrace[kCmdTraceSize] = {};
    UINT cmdTraceCursor = 0;

    struct CopyB2TRecord {
        int heapType;
        long long srcOffset;
        UINT srcRowBytes;
        UINT dxgiFormat;
        UINT64 dstWidth;
        UINT dstHeight;
        int mip;
        int layer;
        int copyW;
        int copyH;
        char mode;
    };
    static constexpr UINT kCopyB2TTraceSize = 8;
    CopyB2TRecord copyB2TTrace[kCopyB2TTraceSize] = {};
    UINT copyB2TTraceCursor = 0;

    ComPtr<ID3D12CommandAllocator>& currentAllocator() {
        return allocators[currentListSlot];
    }
};

inline void traceCmd(CommandContext* ctx, const char* op, uint64_t a = 0, uint32_t b = 0, uint32_t c = 0) {
    if (!ctx) return;
    const UINT idx = ctx->cmdTraceCursor++ & (CommandContext::kCmdTraceSize - 1u);
    ctx->cmdTrace[idx] = { op, a, b, c };
}

// Wave 2B: invalidate all cached command-list bindings (begin list, ExecuteBundle, etc.).
inline void invalidateCommandStateCaches(CommandContext* ctx) {
    if (!ctx) return;
    ctx->cachedPso = nullptr;
    for (int i = 0; i < 16; ++i) {
        ctx->vbCacheValid[i] = false;
        ctx->rootCbvCacheValid[i] = false;
    }
    ctx->ibCacheValid = false;
    ctx->scissorCacheValid = false;
    ctx->viewportCacheValid = false;
    ctx->topologyCacheValid = false;
    ctx->topologyCache = D3D_PRIMITIVE_TOPOLOGY_UNDEFINED;
    ctx->omTargetsCacheValid = false;
    ctx->omRtvCountCache = 0;
    ctx->omHasDsvCache = false;
    ctx->srvTableCacheValid = false;
    ctx->srvTableRootIndex = UINT_MAX;
    ctx->srvCacheCount = 0;
}

// Wave 2B: single-lookup transition helper that appends to a batched barrier array.
inline bool appendTransition(CommandContext* ctx, ID3D12Resource* res,
    D3D12_RESOURCE_STATES fromInitial, D3D12_RESOURCE_STATES to,
    D3D12_RESOURCE_BARRIER* barriers, UINT& count, UINT maxCount) {
    if (!ctx || !res) return false;
    const uintptr_t rp = reinterpret_cast<uintptr_t>(res);
    const UINT scIdx = static_cast<UINT>(
        ((rp >> 6) ^ (rp >> 12)) & (CommandContext::kStateCacheSize - 1));
    if (ctx->stateCache[scIdx].res == res && ctx->stateCache[scIdx].state == to) {
        return false;
    }
    auto& m = ctx->resourceState;
    auto it = m.find(res);
    D3D12_RESOURCE_STATES from;
    if (it != m.end()) {
        from = it->second;
        if (from == to) {
            ctx->stateCache[scIdx] = { res, to };
            return false;
        }
        it->second = to;
    } else {
        from = fromInitial;
        if (from == to) {
            ctx->stateCache[scIdx] = { res, to };
            return false;
        }
        m.emplace(res, to);
    }
    ctx->stateCache[scIdx] = { res, to };
    if (count == maxCount) {
        ctx->commandList->ResourceBarrier(count, barriers);
        count = 0;
    }
    D3D12_RESOURCE_BARRIER& b = barriers[count++];
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = from;
    b.Transition.StateAfter = to;
    return true;
}

// 创建命令上下文：3 个 allocator + command list + fence + event。
CommandContext* createCommandEncoder(std::string& err);
// Custom ring depth (frame-gen/multi-frame present submits multiple lists per real frame).
CommandContext* createCommandEncoderWithRing(UINT ringSlots, std::string& err);
void destroyCommandEncoder(CommandContext* ctx);

// 开始录制：先等待 GPU 完成 waitForValue 对应的提交（若 waitForValue > 0），
// 再 Reset 当前 allocator + list。用于异步多线程场景，确保 allocator 不被
// 还在使用的 GPU 命令列表引用时覆写。waitForValue == 0 时跳过等待（兼容原有
// 单线程路径及 createBuffer 一次性路径）。
bool beginCommandList(CommandContext* ctx, std::string& err);
bool beginCommandListWithWait(CommandContext* ctx, UINT64 waitForValue, std::string& err);
// 结束录制：Close list（之后可提交）。
bool endCommandList(CommandContext* ctx, std::string& err);
// 提交：ExecuteCommandLists + Signal(fence, ++fenceValue)。
// 非阻塞（GPU 异步执行）；fence 信号值同时写入当前 active surface 的 per-backbuffer 记录。
// 返回本次提交的 fence value。
UINT64 submitCommandList(CommandContext* ctx, std::string& err);
// Submit a specific ring slot using snapshotted surface/backbuffer index.
// When alreadyClosed is true, endCommandList() has already run on the producer thread.
UINT64 submitCommandListSlot(CommandContext* ctx, UINT listSlot,
    Dx12Surface* surface, int backBufferIdx, bool alreadyClosed, std::string& err);
// 等待 fence 值达到 value；timeoutNs 为纳秒。返回是否完成。
bool waitForFenceValue(CommandContext* ctx, UINT64 value, UINT64 timeoutNs,
    std::string& err);
// 当前 fence value（Java 侧 createFence 记录用）。
UINT64 currentFenceValue(CommandContext* ctx);

}  // namespace dx12mc
