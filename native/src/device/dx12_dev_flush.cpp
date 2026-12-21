#include "dx12_device_internal.h"

namespace dx12mc {
namespace dev {

std::string hrText(HRESULT hr) {
    char buf[64];
    snprintf(buf, sizeof(buf), "HRESULT 0x%08lX", (unsigned long)hr);
    return buf;
}

// 创建 adapter 查询用的 factory + LUID 适配器枚举
std::string queryAdapterName(ID3D12Device* dev) {
    try {
        ComPtr<IDXGIFactory4> factory;
        if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(&factory)))) return "<factory failed>";
        ComPtr<IDXGIAdapter> adapter;
        if (FAILED(factory->EnumAdapterByLuid(dev->GetAdapterLuid(), IID_PPV_ARGS(&adapter))))
            return "<enum adapter failed>";
        DXGI_ADAPTER_DESC desc{};
        if (FAILED(adapter->GetDesc(&desc))) return "<get desc failed>";
        char name[256] = {};
        WideCharToMultiByte(CP_UTF8, 0, desc.Description, -1, name, sizeof(name), nullptr, nullptr);
        return name;
    } catch (...) {
        return "<exception>";
    }
}

// 设备移除诊断：GetDeviceRemovedReason + 调试层最近消息（定位 0x887A0005 根因）。
std::string deviceStatusText() {
    std::string s;
    if (!gCtx.device) return s;
    HRESULT reason = gCtx.device->GetDeviceRemovedReason();
    s += "GetDeviceRemovedReason=" + hrText(reason);
    if (reason != S_OK) {
        ComPtr<ID3D12DeviceRemovedExtendedData> dred;
        if (SUCCEEDED(gCtx.device->QueryInterface(IID_PPV_ARGS(&dred)))) {
            D3D12_DRED_AUTO_BREADCRUMBS_OUTPUT ab{};
            HRESULT abHr = dred->GetAutoBreadcrumbsOutput(&ab);
            if (SUCCEEDED(abHr)) {
                const D3D12_AUTO_BREADCRUMB_NODE* node = ab.pHeadAutoBreadcrumbNode;
                int nodes = 0;
                while (node && nodes < 8) {
                    const UINT last = node->pLastBreadcrumbValue ? *node->pLastBreadcrumbValue : 0u;
                    s += " | DRED_node[" + std::to_string(nodes) + "](";
                    if (node->pCommandListDebugNameA) s += node->pCommandListDebugNameA;
                    s += " last=" + std::to_string(last) + "/" + std::to_string(node->BreadcrumbCount);
                    if (node->pCommandHistory && node->BreadcrumbCount > 0) {
                        UINT lo = (last > 3u) ? (last - 3u) : 0u;
                        UINT hi = std::min(node->BreadcrumbCount, last + 2u);
                        s += " ops=[";
                        for (UINT k = lo; k < hi; ++k) {
                            if (k > lo) s += ",";
                            if (k == last) s += "*";
                            s += std::to_string((int)node->pCommandHistory[k]);
                        }
                        s += "]";
                    }
                    s += ")";
                    node = node->pNext;
                    ++nodes;
                }
                if (nodes == 0) s += " | DRED_ab=empty";
            } else {
                s += " | DRED_ab_hr=" + hrText(abHr);
            }
            D3D12_DRED_PAGE_FAULT_OUTPUT pf{};
            HRESULT pfHr = dred->GetPageFaultAllocationOutput(&pf);
            if (SUCCEEDED(pfHr) && pf.PageFaultVA != 0) {
                char vabuf[64];
                snprintf(vabuf, sizeof(vabuf), " | DRED_PageFaultVA=0x%llX",
                    (unsigned long long)pf.PageFaultVA);
                s += vabuf;
                const D3D12_DRED_ALLOCATION_NODE* an = pf.pHeadExistingAllocationNode;
                int ai = 0;
                while (an && ai < 4) {
                    s += " exist[" + std::to_string(ai) + "]=";
                    s += (an->ObjectNameA ? an->ObjectNameA : "<unnamed>");
                    s += "(t=" + std::to_string((int)an->AllocationType) + ")";
                    an = an->pNext;
                    ++ai;
                }
                const D3D12_DRED_ALLOCATION_NODE* fn = pf.pHeadRecentFreedAllocationNode;
                ai = 0;
                while (fn && ai < 4) {
                    s += " freed[" + std::to_string(ai) + "]=";
                    s += (fn->ObjectNameA ? fn->ObjectNameA : "<unnamed>");
                    s += "(t=" + std::to_string((int)fn->AllocationType) + ")";
                    fn = fn->pNext;
                    ++ai;
                }
            } else if (FAILED(pfHr)) {
                s += " | DRED_pf_hr=" + hrText(pfHr);
            }
        }
    }
    if (gCtx.infoQueue) {
        UINT64 count = gCtx.infoQueue->GetNumStoredMessages();
        UINT64 start = count > 24 ? count - 24 : 0;
        for (UINT64 i = start; i < count; ++i) {
            SIZE_T len = 0;
            if (FAILED(gCtx.infoQueue->GetMessage((UINT)i, nullptr, &len))) continue;
            std::vector<char> buf(len > 0 ? len : 1);
            D3D12_MESSAGE* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
            if (SUCCEEDED(gCtx.infoQueue->GetMessage((UINT)i, msg, &len))) {
                s += " | msg[" + std::to_string((long long)i) + "](";
                s += msg->pDescription ? msg->pDescription : "";
                s += ")";
            }
        }
    }
    return s;
}

// P6 诊断：转储并清空调试层 InfoQueue 消息（每帧开始时调用）。
void dumpInfoQueueMessages() {
    if (!gCtx.infoQueue) return;
    UINT64 count = gCtx.infoQueue->GetNumStoredMessages();
    if (count == 0) return;
    UINT64 start = count > 16 ? count - 16 : 0;
    for (UINT64 i = start; i < count; ++i) {
        SIZE_T len = 0;
        if (FAILED(gCtx.infoQueue->GetMessage((UINT)i, nullptr, &len))) continue;
        std::vector<char> buf(len > 0 ? len : 1);
        D3D12_MESSAGE* msg = reinterpret_cast<D3D12_MESSAGE*>(buf.data());
        if (SUCCEEDED(gCtx.infoQueue->GetMessage((UINT)i, msg, &len))) {
            const char* sev = "?";
            switch (msg->Severity) {
                case D3D12_MESSAGE_SEVERITY_CORRUPTION: sev = "CORRUPTION"; break;
                case D3D12_MESSAGE_SEVERITY_ERROR: sev = "ERROR"; break;
                case D3D12_MESSAGE_SEVERITY_WARNING: sev = "WARNING"; break;
                case D3D12_MESSAGE_SEVERITY_INFO: sev = "INFO"; break;
                default: break;
            }
            dbgLog("InfoQueue[%s] %s", sev, msg->pDescription ? msg->pDescription : "");
        }
    }
    gCtx.infoQueue->ClearStoredMessages();
}

}  // namespace dev

using namespace dev;

// 释放所有 pending 删除对象。调用前提：没有打开的命令列表（全部已提交并
// 同步等待完成），此时被删资源不再被任何命令列表引用，可安全释放。
void flushPendingDeletes(bool force, bool timeBudgeted) {
    // Relaxed atomic fast-exit: skip InterlockedExchange, GetCompletedValue, and
    // gPendingMutex entirely on frames with nothing queued for deletion.
    if (!force && gPendingDeleteCount.load(std::memory_order_relaxed) == 0) {
        return;
    }
    // P44：重入/并发保护。拿到锁的线程先跑完，另一线程直接返回（对象留待下次 flush）。
    if (InterlockedExchange(&gPdInProgress, 1) != 0) {
        dbgLogDebug("flushPendingDeletes: concurrent/re-entrant call skipped (pending=%lld)",
            (long long)pendingDeletesCount());
        return;
    }
    const bool applyBudget = (timeBudgeted && !force);
    static constexpr size_t kBudgetMaxDeletes = 128;
    static const LONGLONG sDeleteBudgetUs =
        readEnvClampedUs("DX12_DELETE_BUDGET_US", 150, 0, 50000);
    // P46 fix：只摘出 GPU 确已完成（queueFence 已推进到 requiredFence）的条目。
    UINT64 gpuDone = UINT64_MAX;
    if (!force && gCtx.queueFence) {
        gpuDone = gCtx.queueFence->GetCompletedValue();
    }
    // P47 fix（#921 根因）：先把"阻塞于打开列表"的条目回填为真实门槛。
    const bool canResolveBlocked = (gOpenListCount == 0);
    const UINT64 resolveFence = gCtx.queueFenceValue;
    static std::vector<PendingDelete> sLocal;
    static std::vector<PendingDelete> sKeep;
    sLocal.clear();
    {
        std::lock_guard<std::mutex> lk(gPendingMutex);
        if (gPendingDeletes.empty()) {
            InterlockedExchange(&gPdInProgress, 0);
            return;
        }
        sKeep.clear();
        if (sKeep.capacity() < gPendingDeletes.size()) {
            sKeep.reserve(gPendingDeletes.size());
        }
        for (PendingDelete& pd : gPendingDeletes) {
            if (force) {
                sLocal.push_back(pd);
                continue;
            }
            if (pd.requiredFence == kFenceBlockedByOpenList) {
                if (!canResolveBlocked) { sKeep.push_back(pd); continue; }
                pd.requiredFence = resolveFence;  // 回填后随下一帧 gpuDone 推进释放
            }
            if (pd.requiredFence <= gpuDone &&
                (!applyBudget || sLocal.size() < kBudgetMaxDeletes)) {
                sLocal.push_back(pd);
            } else {
                sKeep.push_back(pd);
            }
        }
        gPendingDeletes.swap(sKeep);
        gPendingDeleteCount.store(gPendingDeletes.size(), std::memory_order_release);
        sKeep.clear();
    }
    gPdDeletingTotal = (long)sLocal.size();
    if (gPdDeletingTotal > 0) {
        dbgLogDebug("flushPendingDeletes: begin count=%ld deferred=%lld gpuDone=%llu",
            gPdDeletingTotal, (long long)pendingDeletesCount(),
            (unsigned long long)gpuDone);
    }
    static std::vector<Dx12Object*> sToDestroy;
    sToDestroy.clear();
    const LONGLONG deleteDeadline = (applyBudget && sDeleteBudgetUs > 0)
        ? (qpcNow() + usToQpcTicks(sDeleteBudgetUs))
        : 0;
    size_t processedCount = 0;
    for (size_t i = 0; i < sLocal.size(); ++i) {
        if (applyBudget && i > 0 && deleteDeadline > 0 && qpcNow() >= deleteDeadline) {
            break;
        }
        Dx12Object* o = sLocal[i].obj;
        if (o->descSlot >= 0) {
            std::lock_guard<std::mutex> lk(gFreeSlotMutex);
            if (o->kind == Dx12Object::Kind::TextureView) {
                gFreeSrvSlots.push_back((UINT)o->descSlot);
            } else if (o->kind == Dx12Object::Kind::Sampler) {
                gFreeSamplerSlots.push_back((UINT)o->descSlot);
            }
        }
        gPdDeletingObj = o;
        gPdDeletingIndex = (long)i;
        // P60：Buffer 转入复用池（而非 delete），force=true 时仍直接释放。
        if (!force && o->kind == Dx12Object::Kind::Buffer) {
            recyclePooledBuffer(o, &sToDestroy);
            processedCount = i + 1;
            continue;
        }
        if (o->kind == Dx12Object::Kind::Texture && o->resource) {
            invalidateBlitSrvCacheFor(o->resource.Get());
        }
        if (force) {
            releaseDx12ObjectResources(o, gPresentedFramesAtomic.load(std::memory_order_relaxed));
            delete o;
        } else {
            sToDestroy.push_back(o);
        }
        processedCount = i + 1;
    }
    if (!sToDestroy.empty()) {
        enqueueDestroyObjects(sToDestroy);
    }
    if (processedCount < sLocal.size()) {
        std::lock_guard<std::mutex> lk(gPendingMutex);
        gPendingDeletes.insert(gPendingDeletes.end(),
            sLocal.begin() + (ptrdiff_t)processedCount, sLocal.end());
        gPendingDeleteCount.store(gPendingDeletes.size(), std::memory_order_release);
    }
    sLocal.clear();
    gPdDeletingObj = nullptr;
    gPdDeletingIndex = -1;
    gPdDeletingTotal = 0;
    InterlockedExchange(&gPdInProgress, 0);
    dbgLogDebug("flushPendingDeletes: done");
}

}  // namespace dx12mc
