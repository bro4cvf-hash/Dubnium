// TLSF vertex mega-arena allocator and staging ring helpers for dx12_gpu_terrain.

#include "dx12_gpu_terrain_internal.h"

namespace dx12mc::gpu_terrain::detail {

namespace {

inline void tlsfMappingInsert(uint32_t size, uint8_t& fl, uint8_t& sl) {
    if (size < kTlsfSlCount) {
        fl = 0;
        sl = static_cast<uint8_t>(size);
        return;
    }
    unsigned long idx = 0;
    _BitScanReverse(&idx, size);
    const uint32_t shift = static_cast<uint32_t>(idx) - kTlsfSlShift;
    fl = static_cast<uint8_t>(shift + 1u);
    sl = static_cast<uint8_t>((size >> shift) & (kTlsfSlCount - 1u));
}

inline bool tlsfMappingSearch(uint32_t size, uint8_t& fl, uint8_t& sl) {
    if (size == 0u || size > (1u << 30)) return false;
    if (size >= kTlsfSlCount) {
        unsigned long idx = 0;
        _BitScanReverse(&idx, size);
        const uint32_t round = (1u << (static_cast<uint32_t>(idx) - kTlsfSlShift)) - 1u;
        if ((size & round) != 0u) {
            size += round;
        }
    }
    tlsfMappingInsert(size, fl, sl);
    return fl < kTlsfFlCount;
}

int tlsfAllocNodeLocked() {
    if (!gState.tlsfFreeNodes.empty()) {
        int idx = gState.tlsfFreeNodes.back();
        gState.tlsfFreeNodes.pop_back();
        gState.tlsfNodes[idx] = {};
        gState.tlsfNodes[idx].inUse = true;
        return idx;
    }
    int idx = static_cast<int>(gState.tlsfNodes.size());
    TlsfNode n{};
    n.inUse = true;
    gState.tlsfNodes.push_back(n);
    return idx;
}

void tlsfReleaseNodeLocked(int idx) {
    gState.tlsfNodes[idx].inUse = false;
    gState.tlsfNodes[idx].prevFree = -1;
    gState.tlsfNodes[idx].nextFree = -1;
    gState.tlsfFreeNodes.push_back(idx);
}

void tlsfUnlinkBinLocked(int idx) {
    TlsfNode& n = gState.tlsfNodes[idx];
    if (n.prevFree >= 0) {
        gState.tlsfNodes[n.prevFree].nextFree = n.nextFree;
    } else {
        gState.tlsfBins[n.fl][n.sl] = n.nextFree;
    }
    if (n.nextFree >= 0) {
        gState.tlsfNodes[n.nextFree].prevFree = n.prevFree;
    }
    if (gState.tlsfBins[n.fl][n.sl] < 0) {
        gState.tlsfSlBitmap[n.fl] &= static_cast<uint16_t>(~(1u << n.sl));
        if (gState.tlsfSlBitmap[n.fl] == 0u) {
            gState.tlsfFlBitmap &= ~(1u << n.fl);
        }
    }
    n.prevFree = -1;
    n.nextFree = -1;
}

}  // namespace

void tlsfResetLocked() {
    gState.tlsfNodes.clear();
    gState.tlsfFreeNodes.clear();
    std::memset(gState.tlsfBins, 0xFF, sizeof(gState.tlsfBins));  // -1 sentinel
    gState.tlsfFlBitmap = 0;
    std::memset(gState.tlsfSlBitmap, 0, sizeof(gState.tlsfSlBitmap));
    gState.freeByStart.clear();
    gState.freeByEnd.clear();
}

void tlsfRemoveFreeBlockLocked(int idx) {
    const TlsfNode& n = gState.tlsfNodes[idx];
    gState.freeByStart.erase(n.offset);
    gState.freeByEnd.erase(n.offset + n.count);
    tlsfUnlinkBinLocked(idx);
    tlsfReleaseNodeLocked(idx);
}

void tlsfInsertFreeBlockLocked(int offset, int count) {
    if (count <= 0) return;
    // Coalesce with immediate left neighbor.
    auto itPrev = gState.freeByEnd.find(offset);
    if (itPrev != gState.freeByEnd.end()) {
        int prevIdx = itPrev->second;
        int prevOff = gState.tlsfNodes[prevIdx].offset;
        int prevCnt = gState.tlsfNodes[prevIdx].count;
        tlsfRemoveFreeBlockLocked(prevIdx);
        offset = prevOff;
        count += prevCnt;
    }
    // Coalesce with immediate right neighbor.
    auto itNext = gState.freeByStart.find(offset + count);
    if (itNext != gState.freeByStart.end()) {
        int nextIdx = itNext->second;
        int nextCnt = gState.tlsfNodes[nextIdx].count;
        tlsfRemoveFreeBlockLocked(nextIdx);
        count += nextCnt;
    }

    uint8_t fl = 0, sl = 0;
    tlsfMappingInsert(static_cast<uint32_t>(count), fl, sl);
    if (fl >= kTlsfFlCount) fl = kTlsfFlCount - 1;

    int idx = tlsfAllocNodeLocked();
    TlsfNode& n = gState.tlsfNodes[idx];
    n.offset = offset;
    n.count = count;
    n.fl = fl;
    n.sl = sl;
    n.prevFree = -1;
    n.nextFree = gState.tlsfBins[fl][sl];
    if (n.nextFree >= 0) {
        gState.tlsfNodes[n.nextFree].prevFree = idx;
    }
    gState.tlsfBins[fl][sl] = idx;
    gState.tlsfSlBitmap[fl] |= static_cast<uint16_t>(1u << sl);
    gState.tlsfFlBitmap |= (1u << fl);
    gState.freeByStart[offset] = idx;
    gState.freeByEnd[offset + count] = idx;
}

int tlsfFindSuitableLocked(int reqCount) {
    uint32_t sz = static_cast<uint32_t>(reqCount);
    // Quick exact-bin peek (up to 4 nodes) for zero-waste reuse of same-size freed blocks.
    uint8_t insFl = 0, insSl = 0;
    tlsfMappingInsert(sz, insFl, insSl);
    if (insFl < kTlsfFlCount) {
        int cur = gState.tlsfBins[insFl][insSl];
        int best = -1;
        int bestCount = INT_MAX;
        for (int probe = 0; cur >= 0 && probe < 4; ++probe, cur = gState.tlsfNodes[cur].nextFree) {
            int c = gState.tlsfNodes[cur].count;
            if (c >= reqCount && c < bestCount) {
                best = cur;
                bestCount = c;
                if (c == reqCount) return best;
            }
        }
        if (best >= 0) return best;
    }

    uint8_t fl = 0, sl = 0;
    if (!tlsfMappingSearch(sz, fl, sl)) return -1;

    uint32_t slMap = static_cast<uint32_t>(gState.tlsfSlBitmap[fl]) & (~0u << sl);
    if (slMap == 0u) {
        if (fl + 1u >= kTlsfFlCount) return -1;
        uint32_t flMap = gState.tlsfFlBitmap & (~0u << (fl + 1u));
        if (flMap == 0u) return -1;
        unsigned long nextFl = 0;
        _BitScanForward(&nextFl, flMap);
        fl = static_cast<uint8_t>(nextFl);
        slMap = gState.tlsfSlBitmap[fl];
    }
    unsigned long foundSl = 0;
    _BitScanForward(&foundSl, slMap);
    return gState.tlsfBins[fl][foundSl];
}

void reclaimDeferredFreesLocked() {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    if (completed == UINT64_MAX) return;  // device removed

    size_t write = 0;
    for (size_t i = 0; i < gState.deferredFrees.size(); ++i) {
        const DeferredFree& df = gState.deferredFrees[i];
        if (completed >= df.fenceValue) {
            tlsfInsertFreeBlockLocked(df.offset, df.count);
            gState.usedVertices -= df.count;
            if (gState.usedVertices < 0) gState.usedVertices = 0;
        } else {
            gState.deferredFrees[write++] = df;
        }
    }
    gState.deferredFrees.resize(write);
}

void recycleStagingSlotIfDoneLocked(UINT slot) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.queueFence || slot >= kFrameSlots) return;
    uint64_t completed = dc.queueFence->GetCompletedValue();
    if (completed == UINT64_MAX) return;  // device removed
    if (completed < gState.slotPendingFence[slot]) return;
    if (gState.slotCopyFence[slot] > 0) {
        uint64_t copyDone = completedCopyFenceValue();
        if (copyDone == UINT64_MAX || copyDone < gState.slotCopyFence[slot]) return;
    }
    if (gState.stagingPendingCount[slot] > 0u) return;
    gState.stagingCursor[slot] = 0;
    for (auto& ob : gState.overflow[slot]) {
        if (ob.res && ob.mapped && ob.size > 0 &&
            gState.overflowPoolBytes + ob.size <= kOverflowPoolMaxBytes) {
            gState.overflowPoolBytes += ob.size;
            gState.overflowPool.push_back(std::move(ob));
        } else if (ob.res && ob.mapped) {
            ob.res->Unmap(0, nullptr);
        }
    }
    gState.overflow[slot].clear();
}

void updateValidHighWaterLocked(uint32_t slot, bool nowValid) {
    uint32_t hw = gState.validHighWater.load(std::memory_order_relaxed);
    if (nowValid) {
        if (slot + 1u > hw) {
            gState.validHighWater.store(slot + 1u, std::memory_order_release);
        }
    } else if (slot + 1u == hw) {
        uint32_t nextHw = slot;
        while (nextHw > 0u && gState.sectionValid[nextHw - 1u] == 0u) {
            --nextHw;
        }
        gState.validHighWater.store(nextHw, std::memory_order_release);
    }
}

bool stageBytesLocked(const void* data, size_t size, uint64_t align,
    ID3D12Resource*& outRes, uint64_t& outOffset) {
    if (size == 0) return false;
    UINT slot = gState.activeUploadSlot;
    if (!gState.stagingPtr[slot]) {
        // Lazily allocate legacy staging slot on first uploadVertices()/updateSection() call.
        // When using dx12_scene's batched staticUploadSlab, 0 bytes are allocated here.
        DeviceContext& dc = deviceContextForJni();
        if (dc.device) {
            ComPtr<ID3D12Resource> ring = createBufferRes(dc.device.Get(),
                D3D12_HEAP_TYPE_UPLOAD, kStagingSlotBytes, D3D12_RESOURCE_FLAG_NONE,
                D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_staging_lazy");
            if (ring) {
                D3D12_RANGE noRead{ 0, 0 };
                void* p = nullptr;
                if (SUCCEEDED(ring->Map(0, &noRead, &p)) && p) {
                    gState.stagingRing[slot] = std::move(ring);
                    gState.stagingPtr[slot] = static_cast<uint8_t*>(p);
                    gState.stagingCursor[slot] = 0;
                }
            }
        }
    }
    uint64_t cur = alignUp(gState.stagingCursor[slot], align);
    if (cur + size <= kStagingSlotBytes && gState.stagingPtr[slot]) {
        std::memcpy(gState.stagingPtr[slot] + cur, data, size);
        gState.stagingCursor[slot] = cur + size;
        outRes = gState.stagingRing[slot].Get();
        outOffset = cur;
        return true;
    }

    // Overflow: reuse a best-fit pooled UPLOAD buffer before allocating a new one
    uint64_t allocSize = alignUp(static_cast<uint64_t>(size), 65536);
    size_t bestIdx = SIZE_MAX;
    uint64_t bestSize = UINT64_MAX;
    for (size_t i = 0; i < gState.overflowPool.size(); ++i) {
        const auto& cand = gState.overflowPool[i];
        if (cand.res && cand.mapped && cand.size >= allocSize && cand.size < bestSize) {
            bestIdx = i;
            bestSize = cand.size;
        }
    }
    if (bestIdx != SIZE_MAX) {
        OverflowBuf reused = std::move(gState.overflowPool[bestIdx]);
        if (bestIdx + 1 < gState.overflowPool.size()) {
            gState.overflowPool[bestIdx] = std::move(gState.overflowPool.back());
        }
        gState.overflowPool.pop_back();
        gState.overflowPoolBytes -= reused.size;
        std::memcpy(reused.mapped, data, size);
        outRes = reused.res.Get();
        outOffset = 0;
        gState.overflow[slot].push_back(std::move(reused));
        return true;
    }

    DeviceContext& dc = deviceContextForJni();
    if (!dc.device) return false;
    ComPtr<ID3D12Resource> ov = createBufferRes(dc.device.Get(),
        D3D12_HEAP_TYPE_UPLOAD, allocSize, D3D12_RESOURCE_FLAG_NONE,
        D3D12_RESOURCE_STATE_GENERIC_READ, "gpu_terrain_overflow_staging");
    if (!ov) return false;
    void* mapped = nullptr;
    D3D12_RANGE noRead{ 0, 0 };
    if (FAILED(ov->Map(0, &noRead, &mapped)) || !mapped) return false;
    std::memcpy(mapped, data, size);
    outRes = ov.Get();
    outOffset = 0;
    gState.overflow[slot].push_back({ std::move(ov), allocSize, mapped });
    return true;
}

}  // namespace dx12mc::gpu_terrain::detail
