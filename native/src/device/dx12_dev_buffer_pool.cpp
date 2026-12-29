#include "dx12_device_internal.h"

namespace dx12mc::dev {

// ---------------------------------------------------------------------------
// P60：Buffer 复用池（deferred-free allocator）。
// W7-A: O(1) partitioned buffer free-list: [heapIdx][uavIdx][sizeClass].
// ---------------------------------------------------------------------------

// buffer 的 D3D12 资源容量与 UAV 标志（优先读 Dx12Object 创建时缓存值，
// 仅在 bufferCapacity == 0 时回退 GetDesc() 并回填缓存）。
void resolveBufferMeta(Dx12Object* o, UINT64& outCapacity, bool& outIsUav) {
    if (o->bufferCapacity != 0) {
        outCapacity = o->bufferCapacity;
        outIsUav = o->isUav;
        return;
    }
    if (o->resource) {
        const D3D12_RESOURCE_DESC d = o->resource->GetDesc();
        outCapacity = (UINT64)d.Width;
        outIsUav = (d.Flags & D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) != 0;
    } else {
        outCapacity = ((UINT64)o->size + 255ULL) & ~255ULL;
        outIsUav = false;
    }
    o->bufferCapacity = outCapacity;
    o->isUav = outIsUav;
}

// 从按 (heapType, isUav, sizeClass) 分区的复用池 O(1) 取出容量 >= 请求值的 buffer。
// 在 bucket[sc] 内最多检查末尾 16 个条目；若未命中，探测 bucket[sc + 1] 及
// bucket[sc + 2]（仅复用 capacity <= requested * 4 的条目，对齐 MC 26.3 MAX_REUSE_SIZE_FACTOR）。
Dx12Object* takePooledBuffer(D3D12_HEAP_TYPE heapType, UINT64 capacity,
    D3D12_RESOURCE_FLAGS flags) {
    const int h = poolHeapIndex(heapType);
    if (h < 0) return nullptr;
    const int sc = poolSizeClassFor(capacity);
    // P69：要求 UAV 的 buffer 绝不能复用没带 ALLOW_UNORDERED_ACCESS 的资源，
    // 否则 CreateUnorderedAccessView / 状态过渡会失败。
    const bool needUav =
        (flags & D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) != 0;
    const UINT64 maxReuseCapacity =
        (capacity <= UINT64_MAX / 4ULL) ? (capacity * 4ULL) : UINT64_MAX;
    std::lock_guard<std::mutex> lk(gFreeBufferMutex);
    auto tryTake = [&](int u, int b) -> Dx12Object* {
        if (b >= kPoolSizeClassCount) return nullptr;
        auto& vec = gFreeBuckets[h][u][b];
        if (vec.empty()) return nullptr;
        size_t maxProbe = 1;
        if (b == sc) {
            maxProbe = (b == kPoolSizeClassCount - 1)
                ? vec.size()
                : std::min<size_t>(vec.size(), 16);
        }
        const bool enforceFactorCap = (b >= sc + 2);
        for (size_t p = 0; p < maxProbe; ++p) {
            const size_t idx = vec.size() - 1 - p;
            PooledBuffer& pb = vec[idx];
            if (pb.capacity >= capacity && (!enforceFactorCap || pb.capacity <= maxReuseCapacity)) {
                Dx12Object* obj = pb.obj;
                gFreeBufferBytes -= pb.capacity;
                if (idx != vec.size() - 1) {
                    pb = vec.back();
                }
                vec.pop_back();
                return obj;
            }
        }
        return nullptr;
    };
    const int primaryUav = needUav ? 1 : 0;
    if (Dx12Object* hit = tryTake(primaryUav, sc)) return hit;
    if (Dx12Object* hit = tryTake(primaryUav, sc + 1)) return hit;
    if (Dx12Object* hit = tryTake(primaryUav, sc + 2)) return hit;
    if (!needUav) {
        if (Dx12Object* hit = tryTake(1, sc)) return hit;
        if (Dx12Object* hit = tryTake(1, sc + 1)) return hit;
        if (Dx12Object* hit = tryTake(1, sc + 2)) return hit;
    }
    return nullptr;
}

// 把 fence 已覆盖的 buffer 归还复用池（零 GetDesc COM 调用）；超容量则延迟到后台销毁线程释放。
void recyclePooledBuffer(Dx12Object* obj, std::vector<Dx12Object*>* outOverflow) {
    const int h = poolHeapIndex(obj->heapType);
    if (h < 0) {
        if (outOverflow) {
            outOverflow->push_back(obj);
        } else {
            enqueueDestroyObject(obj);
        }
        return;
    }
    UINT64 capacity = 0;
    bool isUav = false;
    resolveBufferMeta(obj, capacity, isUav);
    const int u = isUav ? 1 : 0;
    const int sc = poolSizeClassFor(capacity);
    const uint64_t frame = gPresentedFramesAtomic.load(std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lk(gFreeBufferMutex);
        if (gFreeBufferBytes + capacity <= gMaxFreeBufferBytes.load(std::memory_order_relaxed)) {
            gFreeBuckets[h][u][sc].push_back(PooledBuffer{obj, capacity, isUav, frame});
            gFreeBufferBytes += capacity;
            return;
        }
    }
    if (outOverflow) {
        outOverflow->push_back(obj);
    } else {
        enqueueDestroyObject(obj);
    }
}

void trimPooledBuffers(uint64_t currentFrame, uint64_t maxIdleFrames, bool aggressive,
                       std::vector<Dx12Object*>* outEvicted) {
    const size_t cap = gMaxFreeBufferBytes.load(std::memory_order_relaxed);
    std::vector<Dx12Object*> evicted;
    {
        std::lock_guard<std::mutex> lk(gFreeBufferMutex);
        for (int h = 0; h < kPoolHeapCount; ++h) {
            for (int u = 0; u < kPoolUavCount; ++u) {
                for (int sc = 0; sc < kPoolSizeClassCount; ++sc) {
                    auto& vec = gFreeBuckets[h][u][sc];
                    if (vec.empty()) continue;
                    size_t w = 0;
                    for (size_t i = 0; i < vec.size(); ++i) {
                        PooledBuffer& pb = vec[i];
                        const bool idleTooLong = (currentFrame >= pb.lastRecycledFrame) &&
                            (currentFrame - pb.lastRecycledFrame > maxIdleFrames);
                        const bool overCap = (gFreeBufferBytes > cap);
                        if (aggressive || idleTooLong || overCap) {
                            gFreeBufferBytes -= pb.capacity;
                            evicted.push_back(pb.obj);
                        } else {
                            if (w != i) vec[w] = pb;
                            ++w;
                        }
                    }
                    vec.resize(w);
                }
            }
        }
    }
    if (outEvicted) {
        outEvicted->insert(outEvicted->end(), evicted.begin(), evicted.end());
        return;
    }
    if (aggressive) {
        for (Dx12Object* o : evicted) {
            releaseDx12ObjectResources(o, currentFrame);
            delete o;
        }
    } else {
        enqueueDestroyObjects(evicted);
    }
}

}  // namespace dx12mc::dev
