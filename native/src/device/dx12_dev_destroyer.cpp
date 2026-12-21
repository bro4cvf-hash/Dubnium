#include "dx12_device_internal.h"

namespace dx12mc::dev {

// Wave 5B: Dedicated low-priority background thread for COM Resource/Heap teardown
// and periodic VRAM budget / pool maintenance (eliminates render-thread stalls).
// Lock ordering: gDestroyMutex is a leaf lock — NEVER acquire gFreeBufferMutex,
// gPendingMutex, gFreeSlotMutex, or gHeapPool::m_mutex while holding gDestroyMutex.

void releaseDx12ObjectResources(Dx12Object* o, uint64_t currentFrame) {
    if (!o) return;
    if (o->kind == Dx12Object::Kind::Buffer && o->mappedPtr) {
        if (o->resource) {
            o->resource->Unmap(0, nullptr);
        }
        o->mappedPtr = nullptr;
    }
    if (o->kind == Dx12Object::Kind::Buffer && o->placedHandle.valid()) {
        o->resource.Reset();
        gHeapPool.releasePlacedAllocation(o->placedHandle, currentFrame);
        o->placedHandle = {};
    }
}

void enqueueDestroyResources(std::vector<ComPtr<ID3D12Resource>>& resources) {
    if (resources.empty()) return;
    {
        std::lock_guard<std::mutex> lk(gDestroyMutex);
        gResourceDestroyQueue.reserve(gResourceDestroyQueue.size() + resources.size());
        for (ComPtr<ID3D12Resource>& r : resources) {
            if (r) {
                gResourceDestroyQueue.push_back(r.Detach());
            }
        }
    }
    resources.clear();
    gDestroyCv.notify_one();
}

void enqueueDestroyObjects(std::vector<Dx12Object*>& objs) {
    if (objs.empty()) return;
    {
        std::lock_guard<std::mutex> lk(gDestroyMutex);
        gDestroyQueue.insert(gDestroyQueue.end(), objs.begin(), objs.end());
    }
    objs.clear();
    gDestroyCv.notify_one();
}

void enqueueDestroyObject(Dx12Object* obj) {
    if (!obj) return;
    {
        std::lock_guard<std::mutex> lk(gDestroyMutex);
        gDestroyQueue.push_back(obj);
    }
    gDestroyCv.notify_one();
}

static void backgroundDestroyerFunc() {
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_BELOW_NORMAL);
    std::vector<Dx12Object*> localObjs;
    std::vector<ID3D12Heap*> localHeaps;
    std::vector<ID3D12Resource*> localResources;
    std::vector<Dx12Object*> evictedBufs;
    std::vector<ID3D12Heap*> detachedHeaps;

    for (;;) {
        localObjs.clear();
        localHeaps.clear();
        localResources.clear();
        bool doMaint = false;
        bool doPsoFlush = false;
        bool doProf = false;
        bool doP3Prof = false;
        uint64_t maintFrame = 0;

        {
            std::unique_lock<std::mutex> lk(gDestroyMutex);
            gDestroyCv.wait(lk, [] {
                return gDestroyStop.load(std::memory_order_acquire) ||
                       !gDestroyQueue.empty() ||
                       !gHeapDestroyQueue.empty() ||
                       !gResourceDestroyQueue.empty() ||
                       gPsoFlushPending.load(std::memory_order_relaxed) ||
                       gP3ProfPending.load(std::memory_order_relaxed) ||
                       gMaintTickPending.load(std::memory_order_relaxed);
            });
            if (!gDestroyQueue.empty()) {
                localObjs.swap(gDestroyQueue);
            }
            if (!gHeapDestroyQueue.empty()) {
                localHeaps.swap(gHeapDestroyQueue);
            }
            if (!gResourceDestroyQueue.empty()) {
                localResources.swap(gResourceDestroyQueue);
            }
            if (gPsoFlushPending.exchange(false, std::memory_order_relaxed)) {
                doPsoFlush = true;
            }
            if (gP3ProfPending.load(std::memory_order_acquire)) {
                doP3Prof = true;
            }
            if (gMaintTickPending.exchange(false, std::memory_order_acq_rel)) {
                doMaint = true;
                maintFrame = gMaintTickFrame.load(std::memory_order_relaxed);
                doProf = gDestroyProfPending.exchange(false, std::memory_order_relaxed);
            }
            if (gDestroyStop.load(std::memory_order_acquire) &&
                localObjs.empty() && localHeaps.empty() && localResources.empty() && !doMaint && !doPsoFlush && !doP3Prof) {
                break;
            }
        }

        const uint64_t curFrame = gPresentedFramesAtomic.load(std::memory_order_relaxed);
        for (Dx12Object* o : localObjs) {
            releaseDx12ObjectResources(o, curFrame);
            delete o;
        }
        for (ID3D12Heap* h : localHeaps) {
            if (h) h->Release();
        }
        for (ID3D12Resource* r : localResources) {
            if (r) r->Release();
        }

        if (doPsoFlush && !gDestroyStop.load(std::memory_order_acquire)) {
            psocache::flushIfDirty(5000);
        }

        if (doP3Prof) {
            P3ProfSnapshot snap = gP3ProfStaging;
            gP3ProfPending.store(false, std::memory_order_release);
            const double inv = 1.0 / (double)kP3ProfWindow;
            auto calcStats = [](float* buf, float& p50, float& p95, float& p99, float& p999, float& mx) {
                std::sort(buf, buf + kP3ProfWindow);
                p50  = buf[kP3ProfWindow / 2];
                p95  = buf[(kP3ProfWindow * 95) / 100];
                p99  = buf[(kP3ProfWindow * 99) / 100];
                p999 = buf[(kP3ProfWindow * 999) / 1000];
                mx   = buf[kP3ProfWindow - 1];
            };
            float wp50, wp95, wp99, wp999, wmax;
            float ip50, ip95, ip99, ip999, imax;
            float ep50, ep95, ep99, ep999, emax;
            float pp50, pp95, pp99, pp999, pmax;
            float tp50, tp95, tp99, tp999, tmax;
            float bp50, bp95, bp99, bp999, bmax;
            calcStats(snap.waitBuf, wp50, wp95, wp99, wp999, wmax);
            calcStats(snap.idleWaitBuf, ip50, ip95, ip99, ip999, imax);
            calcStats(snap.execBuf, ep50, ep95, ep99, ep999, emax);
            calcStats(snap.presentBuf, pp50, pp95, pp99, pp999, pmax);
            calcStats(snap.totalBuf, tp50, tp95, tp99, tp999, tmax);
            calcStats(snap.beginWaitBuf, bp50, bp95, bp99, bp999, bmax);
            const double low1Fps  = (tp99  > 0.0001f) ? (1000.0 / (double)tp99)  : 0.0;
            const double low01Fps = (tp999 > 0.0001f) ? (1000.0 / (double)tp999) : 0.0;
            dbgLog("P3-native prof n=%zu: "
                "waitCmd(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "idleWait(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "exec(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "present(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "beginCmdWait(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "total(avg=%.2f p50=%.2f p95=%.2f p99=%.2f p99.9=%.2f max=%.2f)ms "
                "1%%low=%.1ffps 0.1%%low=%.1ffps",
                kP3ProfWindow,
                snap.waitCmdMs * inv, wp50, wp95, wp99, wp999, wmax,
                snap.idleWaitMs * inv, ip50, ip95, ip99, ip999, imax,
                snap.submitMs * inv, ep50, ep95, ep99, ep999, emax,
                snap.presentMs * inv, pp50, pp95, pp99, pp999, pmax,
                snap.beginWaitMs * inv, bp50, bp95, bp99, bp999, bmax,
                snap.totalMs * inv, tp50, tp95, tp99, tp999, tmax,
                low1Fps, low01Fps);
        }

        if (doMaint && !gDestroyStop.load(std::memory_order_acquire)) {
            const heappool::VramBudgetSnapshot snap =
                heappool::queryVramBudgetCached(gAdapter3.Get());
            const size_t baseCap = gBaseFreeBufferBytes.load(std::memory_order_relaxed);
            const size_t prevCap = gMaxFreeBufferBytes.load(std::memory_order_relaxed);
            const size_t newCap = heappool::recommendedAdaptiveFreeBufferCapBytes(
                baseCap, kMaxFreeBufferBytesDefault, snap);
            gMaxFreeBufferBytes.store(newCap, std::memory_order_relaxed);
            if (newCap != prevCap) {
                dbgLogInfo("[HeapPool] Adaptive freePoolCap %zuMB -> %zuMB (base=%zuMB usage=%lluMB/%lluMB pressure=%u)",
                           prevCap / (1024ull * 1024ull),
                           newCap / (1024ull * 1024ull),
                           baseCap / (1024ull * 1024ull),
                           static_cast<unsigned long long>(snap.currentUsageBytes / (1024ull * 1024ull)),
                           static_cast<unsigned long long>(snap.budgetBytes / (1024ull * 1024ull)),
                           static_cast<unsigned>(snap.pressure));
            }
            const bool critical = (snap.pressure == heappool::VramPressure::Critical);

            evictedBufs.clear();
            trimPooledBuffers(maintFrame, 600, critical, &evictedBufs);
            for (Dx12Object* o : evictedBufs) {
                releaseDx12ObjectResources(o, maintFrame);
                delete o;
            }
            evictedBufs.clear();

            detachedHeaps.clear();
            gHeapPool.trimEmptyHeapsDeferred(maintFrame, 1200, critical, detachedHeaps);
            for (ID3D12Heap* h : detachedHeaps) {
                if (h) h->Release();
            }
            detachedHeaps.clear();

            if (doProf) {
                const heappool::PoolStats hpStats = gHeapPool.getStats();
                const psocache::CacheStats psoStats = psocache::getStats();
                dbgLogInfo("[Prof] frame=%llu heapPool: placed=%llu fallback=%llu active=%llu heaps=(%zu,%zu,%zu) | psoCache: shHit=%llu shMiss=%llu psoHit=%llu psoMiss=%llu",
                    static_cast<unsigned long long>(maintFrame),
                    static_cast<unsigned long long>(hpStats.placedAllocCount),
                    static_cast<unsigned long long>(hpStats.fallbackCount),
                    static_cast<unsigned long long>(hpStats.activePlacedAllocs),
                    hpStats.heapCount[0], hpStats.heapCount[1], hpStats.heapCount[2],
                    static_cast<unsigned long long>(psoStats.shaderHits),
                    static_cast<unsigned long long>(psoStats.shaderMisses),
                    static_cast<unsigned long long>(psoStats.psoHits),
                    static_cast<unsigned long long>(psoStats.psoMisses));
            }
        }
    }
}

void ensureDestroyerStarted() {
    std::lock_guard<std::mutex> lk(gDestroyLifecycleMutex);
    if (!gDestroyThread.joinable()) {
        gDestroyStop.store(false, std::memory_order_release);
        gDestroyThread = std::thread(backgroundDestroyerFunc);
    }
}

void stopAndJoinDestroyer() {
    std::thread toJoin;
    {
        std::lock_guard<std::mutex> lk(gDestroyLifecycleMutex);
        if (gDestroyThread.joinable()) {
            {
                std::lock_guard<std::mutex> qlk(gDestroyMutex);
                gDestroyStop.store(true, std::memory_order_release);
            }
            gDestroyCv.notify_all();
            toJoin = std::move(gDestroyThread);
        }
    }
    if (toJoin.joinable()) {
        toJoin.join();
    }
    std::vector<Dx12Object*> remObjs;
    std::vector<ID3D12Heap*> remHeaps;
    std::vector<ID3D12Resource*> remResources;
    {
        std::lock_guard<std::mutex> qlk(gDestroyMutex);
        remObjs.swap(gDestroyQueue);
        remHeaps.swap(gHeapDestroyQueue);
        remResources.swap(gResourceDestroyQueue);
    }
    const uint64_t curFrame = gPresentedFramesAtomic.load(std::memory_order_relaxed);
    for (Dx12Object* o : remObjs) {
        releaseDx12ObjectResources(o, curFrame);
        delete o;
    }
    for (ID3D12Heap* h : remHeaps) {
        if (h) h->Release();
    }
    for (ID3D12Resource* r : remResources) {
        if (r) r->Release();
    }
    gMaintTickPending.store(false, std::memory_order_relaxed);
    gPsoFlushPending.store(false, std::memory_order_relaxed);
    gDestroyProfPending.store(false, std::memory_order_relaxed);
    gP3ProfPending.store(false, std::memory_order_relaxed);
}

}  // namespace dx12mc::dev
