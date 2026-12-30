#include "dx12_device_internal.h"

namespace dx12mc {

using namespace dev;

static void dumpCopyB2TTrace(const CommandContext* ctx) {
    if (!ctx) return;
    const UINT total = ctx->copyB2TTraceCursor;
    const UINT count = total < CommandContext::kCopyB2TTraceSize ? total : CommandContext::kCopyB2TTraceSize;
    if (count == 0) return;
    const UINT start = total - count;
    std::string out;
    char buf[240];
    UINT shown = 0;
    for (UINT i = 0; i < count; ++i) {
        const auto& r = ctx->copyB2TTrace[(start + i) & (CommandContext::kCopyB2TTraceSize - 1u)];
        snprintf(buf, sizeof(buf),
            " [%c heap=%d src=%p(%llu) off=%lld srb=%u fmt=%u dstRes=%p dst=%llux%u u=0x%x mip=%d lyr=%d at=(%d,%d,%d) sz=%dx%d]",
            r.mode ? r.mode : '?', r.heapType, r.srcRes, (unsigned long long)r.srcResWidth,
            r.srcOffset, r.srcRowBytes, r.dxgiFormat, r.dstRes,
            (unsigned long long)r.dstWidth, r.dstHeight, (unsigned)r.dstUsage,
            r.mip, r.layer, r.dstX, r.dstY, r.dstZ, r.copyW, r.copyH);
        out += buf;
        ++shown;
    }
    if (shown > 0) {
        dbgLog("endCommandList: recentCopyB2T(%u):%s", shown, out.c_str());
    }
}

static std::string dumpLastInfoQueueErrors(UINT maxErrors) {
    ComPtr<ID3D12InfoQueue> iq = gCtx.infoQueue;
    if (!iq && gCtx.device) {
        if (FAILED(gCtx.device->QueryInterface(IID_PPV_ARGS(&iq)))) {
            return {};
        }
    }
    if (!iq) return {};
    const UINT64 count = iq->GetNumStoredMessages();
    if (count == 0) return {};
    std::vector<std::string> hits;
    hits.reserve(maxErrors);
    UINT checked = 0;
    constexpr UINT kMaxScan = 128;
    for (UINT64 idx = count; idx > 0 && hits.size() < maxErrors && checked < kMaxScan; --idx, ++checked) {
        const UINT64 i = idx - 1;
        SIZE_T len = 0;
        if (FAILED(iq->GetMessage((UINT)i, nullptr, &len)) || len == 0) continue;
        std::vector<char> buf(len);
        auto* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
        if (FAILED(iq->GetMessage((UINT)i, msg, &len))) continue;
        if (msg->Severity != D3D12_MESSAGE_SEVERITY_ERROR &&
            msg->Severity != D3D12_MESSAGE_SEVERITY_CORRUPTION) {
            continue;
        }
        const char* sev = (msg->Severity == D3D12_MESSAGE_SEVERITY_CORRUPTION) ? "CORRUPTION" : "ERROR";
        const char* desc = msg->pDescription ? msg->pDescription : "";
        hits.emplace_back(std::string("[") + sev + "] " + desc);
    }
    std::string summary;
    for (auto it = hits.rbegin(); it != hits.rend(); ++it) {
        dbgLog("endCommandList: InfoQueue %s", it->c_str());
        if (!summary.empty()) summary += " | ";
        summary += *it;
    }
    iq->ClearStoredMessages();
    return summary;
}

bool endCommandList(CommandContext* ctx, std::string& err) {
    if (!ctx) { err = "endCommandList: null ctx"; return false; }
    if (!ctx->listOpen) return true;  // 幂等
    if (!flushPendingEndRenderPass(ctx, err)) return false;
    const size_t resStateCount = ctx->resourceStateActive.size();
    struct EndBarrierLog {
        ID3D12Resource* res;
        D3D12_RESOURCE_STATES before;
        D3D12_RESOURCE_STATES after;
        bool isBuffer;
    };
    static constexpr UINT kEndBarrierLogCap = 64;
    EndBarrierLog endBarrierLog[kEndBarrierLogCap];
    UINT endBarrierTotal = 0;
    if (!ctx->resourceStateActive.empty()) {
        // Wave 2B: single pass over resourceState, batching all end-of-list transitions
        // into ResourceBarrier calls (max 64 per flush).
        // UPLOAD/READBACK heap buffers are never inserted into resourceState, so all
        // tracked resources safely transition back to COMMON.
        D3D12_RESOURCE_BARRIER barriers[64];
        UINT barrierCount = 0;
        // D3D12 spec: buffers implicitly decay to COMMON after ExecuteCommandLists
        // when left in read-only states. Never skip textures or writable states.
        constexpr D3D12_RESOURCE_STATES kImplicitBufferDecayMask =
            D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER |
            D3D12_RESOURCE_STATE_INDEX_BUFFER |
            D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE |
            D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE |
            D3D12_RESOURCE_STATE_INDIRECT_ARGUMENT |
            D3D12_RESOURCE_STATE_COPY_SOURCE;
        for (uint32_t activeIdx : ctx->resourceStateActive) {
            const auto& entry = ctx->resourceStateTable[activeIdx];
            ID3D12Resource* res = entry.res;
            D3D12_RESOURCE_STATES cur = entry.state;
            constexpr D3D12_RESOURCE_STATES target = D3D12_RESOURCE_STATE_COMMON;
            if (!res || cur == target) continue;
            if ((cur & ~kImplicitBufferDecayMask) == 0 && entry.isBuffer) {
                continue;
            }
            if (barrierCount == 64) {
                ctx->commandList->ResourceBarrier(barrierCount, barriers);
                barrierCount = 0;
            }
            D3D12_RESOURCE_BARRIER& b = barriers[barrierCount++];
            b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
            b.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
            b.Transition.pResource = res;
            b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
            b.Transition.StateBefore = cur;
            b.Transition.StateAfter = target;
            endBarrierLog[endBarrierTotal & (kEndBarrierLogCap - 1u)] = { res, cur, target, entry.isBuffer };
            ++endBarrierTotal;
        }
        if (barrierCount > 0) {
            ctx->commandList->ResourceBarrier(barrierCount, barriers);
        }
        clearTrackedResStates(ctx);
    }
    // Temporary atlas probe: log exact resource stats of any 1024x512 / 1024x1024 texture
    // in pushDescriptors/submit isn't safe while list is open; capture pointer here.
    resetStateCache(ctx);
    HRESULT hr = ctx->commandList->Close();
    if (FAILED(hr)) {
        const UINT total = ctx->cmdTraceCursor;
        const UINT count = total < CommandContext::kCmdTraceSize ? total : CommandContext::kCmdTraceSize;
        const UINT start = total - count;
        std::string traceStr;
        char tbuf[96];
        for (UINT i = 0; i < count; ++i) {
            const auto& e = ctx->cmdTrace[(start + i) & (CommandContext::kCmdTraceSize - 1u)];
            if (!e.op) continue;
            snprintf(tbuf, sizeof(tbuf), " [%u]%s(0x%llx,%u,%u)", i, e.op, (unsigned long long)e.a, e.b, e.c);
            traceStr += tbuf;
        }
        dbgLog("endCommandList: Close %s FAILED resStates=%zu totalOps=%u trace:%s",
            hrText(hr).c_str(), resStateCount, total, traceStr.c_str());
        // Failure-only diagnostic: dump flushed end-of-list barriers (last up to 64).
        if (endBarrierTotal > 0) {
            const UINT bCount = endBarrierTotal < kEndBarrierLogCap ? endBarrierTotal : kEndBarrierLogCap;
            const UINT bStart = endBarrierTotal - bCount;
            std::string bStr;
            char bbuf[160];
            for (UINT i = 0; i < bCount; ++i) {
                const auto& eb = endBarrierLog[(bStart + i) & (kEndBarrierLogCap - 1u)];
                D3D12_RESOURCE_DESC d{};
                D3D12_HEAP_PROPERTIES hp{};
                if (eb.res) {
                    d = eb.res->GetDesc();
                    eb.res->GetHeapProperties(&hp, nullptr);
                }
                snprintf(bbuf, sizeof(bbuf), " (%p:0x%x->0x%x buf=%d dim=%d %llux%u f=%u h=%d fl=0x%x)",
                    (void*)eb.res, (unsigned)eb.before, (unsigned)eb.after, (int)eb.isBuffer,
                    (int)d.Dimension, (unsigned long long)d.Width, (UINT)d.Height,
                    (UINT)d.Format, (int)hp.Type, (UINT)d.Flags);
                bStr += bbuf;
            }
            dbgLog("endCommandList: flushedEndBarriers=%u (shown=%u):%s",
                endBarrierTotal, bCount, bStr.c_str());
        }
        // Failure-only diagnostic: dump last up to 8 copyB2T calls on this ctx.
        dumpCopyB2TTrace(ctx);
        // P6 诊断：Close 返回 E_INVALIDARG 通常是 debug layer / runtime 的验证错误
        // （UPLOAD heap 非法 transition、未绑定/越界描述符、root 参数未设置、
        // PSO 与 root signature 不匹配等）。附加 InfoQueue 最近消息定位具体非法调用。
        const std::string iqErrors = dumpLastInfoQueueErrors(8);
        if (ctx->currentListSlot < kMaxCommandRing) {
            ctx->slotNeedsRecreate[ctx->currentListSlot] = true;
        }
        err = "endCommandList: Close " + hrText(hr)
            + " fence=" + std::to_string((unsigned long long)ctx->fenceValue)
            + " slot=" + std::to_string((unsigned)ctx->currentListSlot)
            + " nextDraw=" + std::to_string((unsigned)ctx->nextDrawSlot)
            + " inPass=" + std::to_string((int)ctx->inRenderPass)
            + " openLists=" + std::to_string(gOpenListCount.load(std::memory_order_relaxed))
            + " — " + deviceStatusText()
            + (iqErrors.empty() ? std::string() : (" infoQueue=" + iqErrors));
        // Recover cleanly: mark list closed and drop open count so the next frame's
        // beginCommandList resets this errored command list/allocator instead of
        // looping forever on Close() -> E_FAIL (0x80004005).
        ctx->listOpen = 0;
        ctx->inRenderPass = 0;
        ctx->activeColorTargets.clear();
        ctx->activeColorTargetsTouched.clear();
        ctx->activeDepthTarget = nullptr;
        ctx->rtvCache.clear();
        ctx->dsvCache.clear();
        invalidateCommandStateCaches(ctx);
        gOpenListCount.fetch_sub(1, std::memory_order_acq_rel);
        return false;
    }
    ctx->listOpen = 0;
    // P44 fix：gOpenListCount 必须与 listOpen 严格一一对应。
    // 此前 endCommandList 只置 listOpen=0 而不递减计数，导致一次性
    // （device==null）encoder 的 close() 路径（先 end 后 destroy）永远
    // 泄漏计数：destroy 时 listOpen 已为 0，不再递减 → 计数单调上涨 →
    // flushPendingDeletes 饥饿 → 加载末期一次性释放大批对象时崩溃。
    // 现在统一由“listOpen 1→0”的唯一收口点递减；submit / destroy / 渲染
    // 线程 abort 路径不再重复递减。注意此处**不**触发 flush——延迟删除
    // 必须等到渲染线程 present fence 之后（见 renderThread post-present）。
    gOpenListCount.fetch_sub(1, std::memory_order_acq_rel);
    if (getLogLevel() >= 3) {
        dbgLogDebug("endCommandList: openList now=%d ctx=%p",
            gOpenListCount.load(std::memory_order_relaxed), (void*)ctx);
    }
    return true;
}

UINT64 submitCommandListSlot(CommandContext* ctx, UINT listSlot,
    Dx12Surface* surface, int backBufferIdx, bool alreadyClosed, std::string& err) {
    if (!ctx) { err = "submitCommandListSlot: null ctx"; return 0; }
    if (listSlot >= ctx->ringSize || listSlot >= kMaxCommandRing) {
        err = "submitCommandListSlot: invalid listSlot"; return 0;
    }
    // P33 fix：命令列表未打开说明本帧没有任何录制内容。此时若仍执行
    // ExecuteCommandLists，会把**上一条已提交的命令列表**再执行一遍
    // （D3D12 中重复执行同一条 list 是合法的，但会重复写入同一批资源）。
    // 这里按“空帧”处理：不执行，但仍返回当前 queue fence 让调用方继续 present。
    if (!alreadyClosed) {
        if (!ctx->listOpen) {
            dbgLog("submitCommandList: no open list — skip execute (empty frame) ctx=%p", (void*)ctx);
            UINT64 qfv = gCtx.queueFenceValue.load(std::memory_order_acquire);
            return qfv > 0 ? qfv : 1;
        }
        if (!endCommandList(ctx, err)) return 0;
    }
    ID3D12GraphicsCommandList* targetList = ctx->commandLists[listSlot].Get();
    if (!targetList) {
        err = "submitCommandListSlot: null command list"; return 0;
    }
    UINT64 value = ctx->fenceValue + 1;
    // P15 诊断：每 30 帧打印 submit 摘要（含 fence 值 + queueFence）
    if (getLogLevel() >= 2 && (value % 30ULL) == 1) {
        dbgLogInfo("submitCommandList: frame=%llu ctx=%p slot=%u queueFence=%llu",
            (unsigned long long)value, (void*)ctx, (unsigned)listSlot,
            (unsigned long long)gCtx.queueFenceValue.load(std::memory_order_relaxed));
    }
    DBG_LOG_DEBUG("submit: ExecuteCommandLists enter (v->%llu slot=%u)",
        (unsigned long long)value, (unsigned)listSlot);
    ID3D12CommandList* lists[] = { targetList };
    gCtx.queue->ExecuteCommandLists(1, lists);
    value = ++ctx->fenceValue;
    // P55：记录本槽位（listSlot）最后一次提交的 per-list fence，供 3 帧后
    // 的 beginCommandList 等待该槽位 GPU 执行完成后再 Reset 其 list/allocator。
    ctx->slotFence[listSlot] = value;
    // Single FIFO queue: merge per-list and global queue fence signals into one
    // Signal(gCtx.queueFence, qv). ctx->fenceValue remains the per-context counter.
    const UINT64 qv = gCtx.queueFenceValue.fetch_add(1, std::memory_order_acq_rel) + 1;
    if (FAILED(gCtx.queue->Signal(gCtx.queueFence.Get(), qv))) {
        err = "submitCommandList: Signal(queue) failed"; return 0;
    }
    ctx->slotQueueFence[listSlot] = qv;
    ctx->lastSubmitQueueFence = qv;
    ctx->prevFenceValue = value;
    if (getLogLevel() >= 3) {
        dbgLogDebug("renderThread: submitCommandList done ctx=%p slot=%u value=%llu qf=%llu lastQF=%llu",
            (void*)ctx, (unsigned)listSlot, (unsigned long long)value, (unsigned long long)qv,
            (unsigned long long)ctx->lastSubmitQueueFence);
    }
    // P18：记录 per-backbuffer fence 值，供 acquireSurface 按需同步（非阻塞）。
    // submit 本身不等待 GPU，改为在 acquireSurface 中检查重用的 back buffer
    // 是否仍被 GPU 使用（上次 blit 未完成时等待），避免渲染线程阻塞导致鼠标卡顿。
    Dx12Surface* s = surface ? surface : getActiveSurface();
    if (s) {
        const int idx = (backBufferIdx >= 0) ? backBufferIdx : s->currentImageIndex;
        if (idx >= 0 && idx < (int)kSurfaceBufferCount) {
            s->surfaceFences[(size_t)idx].store(qv, std::memory_order_release);
        }
    }
    DBG_LOG_DEBUG("submit: done v=%llu qf=%llu", (unsigned long long)value,
        (unsigned long long)qv);
    return qv;
}

UINT64 submitCommandList(CommandContext* ctx, std::string& err) {
    if (!ctx) { err = "submitCommandList: null ctx"; return 0; }
    return submitCommandListSlot(ctx, ctx->currentListSlot, nullptr, -1, false, err);
}

}  // namespace dx12mc
