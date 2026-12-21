#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

static bool endRenderPassNow(CommandContext* ctx, std::string& err) {
    if (!ctx) { err = "endRenderPass: null ctx"; return false; }
    if (!ctx->inRenderPass) return true;  // 幂等
    DBG_LOG_DEBUG("endRenderPass: ctx=%p", (void*)ctx);
    // P11 修复：附件必须显式回切 COMMON。D3D12 的 RENDER_TARGET/DEPTH_WRITE 属
    // "非可提升状态"，命令列表执行完成时【不会】隐式 decay 回 COMMON（只有
    // COPY_SOURCE/COPY_DEST/UAV 等可提升状态才会）。若此处不显式回切，下一
    // command list 的 beginRenderPass/blit 会按 COMMON 写 barrier 的 Before 状态，
    // 与资源实际状态错配 → 每帧验证 ERROR（"Before state ... does not match"）→
    // GPU 状态错乱 → TDR 冻结（游戏挂死，启动器同 GPU 渲染也卡死）。
    // transitionTextureTo 按本 list 已跟踪状态回切（进入时为 RENDER_TARGET/
    // DEPTH_WRITE），from==to 时自动跳过，幂等。
    // Wave 2B: batch all color + depth attachment returns to COMMON into one ResourceBarrier.
    D3D12_RESOURCE_BARRIER endBarriers[64];
    UINT endBarrierCount = 0;
    for (Dx12Object* tex : ctx->activeColorTargets) {
        if (tex && tex->resource) {
            appendTransition(ctx, tex->resource.Get(), D3D12_RESOURCE_STATE_COMMON,
                D3D12_RESOURCE_STATE_COMMON, endBarriers, endBarrierCount, 64);
        }
    }
    if (ctx->activeDepthTarget && ctx->activeDepthTarget->resource) {
        appendTransition(ctx, ctx->activeDepthTarget->resource.Get(), D3D12_RESOURCE_STATE_COMMON,
            D3D12_RESOURCE_STATE_COMMON, endBarriers, endBarrierCount, 64);
    }
    if (endBarrierCount > 0) {
        ctx->commandList->ResourceBarrier(endBarrierCount, endBarriers);
    }
    // P6 诊断：记录 endRenderPass 前绑定的颜色附件，便于确认渲染目标正确性。
    // P27：降级为 DBG_LOG_DEBUG（数千次 pass 调用 × 高频写文件拖死主线程）。
    if (getLogLevel() >= 3 && ctx->activeColorTargets.size() > 0) {
        for (Dx12Object* tex : ctx->activeColorTargets) {
            if (tex && tex->resource) {
                auto desc = tex->resource->GetDesc();
                DBG_LOG_DEBUG("endRenderPass colorAttach tex=%p dims=%ux%u fmt=%d touched=%d",
                    (void*)tex, (UINT)desc.Width, (UINT)desc.Height,
                    (int)tex->dxgiFormat,
                    (int)std::distance(ctx->activeColorTargets.begin(),
                        std::find(ctx->activeColorTargets.begin(), ctx->activeColorTargets.end(), tex)));
            }
        }
    }
    ctx->activeColorTargets.clear();
    ctx->activeColorTargetsTouched.clear();
    ctx->activeDepthTarget = nullptr;
    ctx->inRenderPass = 0;
    traceCmd(ctx, "endPass", 0, endBarrierCount, 0);
    return true;
}

bool flushPendingEndRenderPass(CommandContext* ctx, std::string& err) {
    if (!ctx) return true;
    // Wave 1F: lock-free common path when no deferred pass end is queued.
    if (gPendingLazyEndCount.load(std::memory_order_acquire) == 0) return true;
    bool needFlush = false;
    {
        std::lock_guard<std::mutex> lk(gLazyPassMu);
        LazyPassState* st = findLazyPassStateLocked(ctx);
        if (st && st->pendingEnd) {
            st->pendingEnd = false;
            gPendingLazyEndCount.fetch_sub(1, std::memory_order_release);
            needFlush = true;
        }
    }
    if (!needFlush) return true;
    return endRenderPassNow(ctx, err);
}

void clearLazyPassState(CommandContext* ctx) {
    std::lock_guard<std::mutex> lk(gLazyPassMu);
    eraseLazyPassStateLocked(ctx);
}

bool endRenderPass(CommandContext* ctx, std::string& err) {
    if (!ctx) { err = "endRenderPass: null ctx"; return false; }
    if (!ctx->inRenderPass) return true;  // 幂等
    {
        std::lock_guard<std::mutex> lk(gLazyPassMu);
        LazyPassState* st = findLazyPassStateLocked(ctx);
        if (st) {
            if (!st->pendingEnd) {
                st->pendingEnd = true;
                gPendingLazyEndCount.fetch_add(1, std::memory_order_release);
            }
            return true;
        }
    }
    return endRenderPassNow(ctx, err);
}

// ---------------------------------------------------------------------------
// Timestamp query pool（P3）
// ---------------------------------------------------------------------------

QueryPool* createQueryPool(int size, std::string& err) {
    if (!ensureDevice(err)) return nullptr;
    if (size <= 0) { err = "createQueryPool: size must be positive"; return nullptr; }
    D3D12_QUERY_HEAP_DESC desc{};
    desc.Type = D3D12_QUERY_HEAP_TYPE_TIMESTAMP;
    desc.Count = (UINT)size;
    auto pool = std::make_unique<QueryPool>();
    if (FAILED(gCtx.device->CreateQueryHeap(&desc, IID_PPV_ARGS(&pool->heap)))) {
        err = "createQueryPool: CreateQueryHeap failed"; return nullptr;
    }
    pool->size = size;
    return pool.release();
}

void destroyQueryPool(QueryPool* pool) {
    delete pool;
}

bool writeTimestampToPool(CommandContext* ctx, QueryPool* pool, int index,
    std::string& err) {
    if (!ctx || !ctx->listOpen) { err = "writeTimestampToPool: no open command list"; return false; }
    if (!pool || index < 0 || index >= pool->size) {
        err = "writeTimestampToPool: invalid index"; return false;
    }
    ctx->commandList->EndQuery(pool->heap.Get(), D3D12_QUERY_TYPE_TIMESTAMP, (UINT)index);
    return true;
}

bool readQueryValue(QueryPool* pool, int index, long long& out, std::string& err) {
    return readQueryValues(pool, index, 1, &out, err);
}

bool readQueryValues(QueryPool* pool, int start, int count, long long* out,
    std::string& err) {
    return resolveQuery(pool, start, count, out, err);
}

unsigned long long getTimestampFrequency() {
    return gCtx.timestampFrequency;
}

}  // namespace dx12mc
