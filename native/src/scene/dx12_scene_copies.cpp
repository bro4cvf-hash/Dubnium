// Barrier batching, staging descriptor writes, and pending copy polling for dx12_scene.

#include "dx12_scene_internal.h"

#include "dx12_device.h"
#include "dx12_timed_lock.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::scene {

void writeSectionDescToStagingLocked(uint32_t slot, const uint8_t* desc176, bool forceInvalid,
                                     bool isExternal) {
    if (!gScene.sectionStagingPtr || slot >= gScene.maxSections) return;
    uint8_t* dst = gScene.sectionStagingPtr + static_cast<size_t>(slot) * kSectionDescBytes;
    std::memcpy(dst, desc176, kSectionDescBytes);
    uint32_t flags = 0;
    std::memcpy(&flags, dst + kSectionDescFlagsOffset, sizeof(flags));
    if (forceInvalid) {
        flags &= ~gpu_terrain::kSectionFlagValid;
    } else {
        flags |= gpu_terrain::kSectionFlagValid;
    }
    std::memcpy(dst + kSectionDescFlagsOffset, &flags, sizeof(flags));
    if (isExternal) {
        gScene.extDirtySectionSlots.push_back(slot);
    } else {
        gScene.dirtySectionSlots.push_back(slot);
        gScene.hasPendingFrameWork.store(true, std::memory_order_release);
    }
}

void flushBatchedBarriers(ID3D12GraphicsCommandList* list,
                          std::vector<D3D12_RESOURCE_BARRIER>& barriers) {
    if (!list || barriers.empty()) return;
    list->ResourceBarrier(static_cast<UINT>(barriers.size()), barriers.data());
    barriers.clear();
}

void queueTransition(ID3D12GraphicsCommandList* list,
                     std::vector<D3D12_RESOURCE_BARRIER>& barriers,
                     ID3D12Resource* res,
                     D3D12_RESOURCE_STATES& currentState,
                     D3D12_RESOURCE_STATES nextState) {
    if (!res || currentState == nextState) return;
    if (barriers.size() >= kMaxBatchedBarriers) {
        flushBatchedBarriers(list, barriers);
    }
    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Flags = D3D12_RESOURCE_BARRIER_FLAG_NONE;
    b.Transition.pResource = res;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = currentState;
    b.Transition.StateAfter = nextState;
    barriers.push_back(b);
    currentState = nextState;
}

void flushPendingInlineCopiesLocked(ID3D12GraphicsCommandList* list) {
    if (gScene.pendingInlineCopies.empty()) return;
    if (!gScene.staticUploadSlab || !gScene.vertexArena) {
        gScene.pendingInlineCopies.clear();
        return;
    }

    queueTransition(list, gScene.barrierBatch,
                    gScene.vertexArena.Get(),
                    gScene.vertexArenaState,
                    D3D12_RESOURCE_STATE_COPY_DEST);
    flushBatchedBarriers(list, gScene.barrierBatch);

    uint64_t maxFence = gScene.completedSyntheticCopyFence.load(std::memory_order_relaxed);
    for (const auto& op : gScene.pendingInlineCopies) {
        list->CopyBufferRegion(gScene.vertexArena.Get(), op.dstOffset,
                               gScene.staticUploadSlab.Get(), op.srcOffset,
                               op.sizeBytes);
        if (op.syntheticFence > maxFence) {
            maxFence = op.syntheticFence;
        }
    }
    gScene.pendingInlineCopies.clear();

    queueTransition(list, gScene.barrierBatch,
                    gScene.vertexArena.Get(),
                    gScene.vertexArenaState,
                    D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER);
    gScene.completedSyntheticCopyFence.store(maxFence, std::memory_order_release);
}

void flushDirtySectionCopiesLocked(ID3D12GraphicsCommandList* list) {
    if (gScene.dirtySectionSlots.empty() || !gScene.sectionStaging || !gScene.sectionBuffer) {
        return;
    }
    queueTransition(list, gScene.barrierBatch,
                    gScene.sectionBuffer.Get(),
                    gScene.sectionBufferState,
                    D3D12_RESOURCE_STATE_COPY_DEST);
    flushBatchedBarriers(list, gScene.barrierBatch);

    for (uint32_t slot : gScene.dirtySectionSlots) {
        if (slot >= gScene.maxSections) continue;
        const UINT64 off = static_cast<UINT64>(slot) * kSectionDescBytes;
        list->CopyBufferRegion(gScene.sectionBuffer.Get(), off,
                               gScene.sectionStaging.Get(), off,
                               kSectionDescBytes);
    }
    gScene.dirtySectionSlots.clear();

    queueTransition(list, gScene.barrierBatch,
                    gScene.sectionBuffer.Get(),
                    gScene.sectionBufferState,
                    D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE);
}

void coalesceContiguousCopies(std::vector<CopyBufferRegionOp>& ops, size_t startIdx) {
    if (startIdx >= ops.size() || (ops.size() - startIdx) <= 1) return;
    std::sort(ops.begin() + static_cast<ptrdiff_t>(startIdx), ops.end(),
              [](const CopyBufferRegionOp& a, const CopyBufferRegionOp& b) {
                  if (a.dstOffset != b.dstOffset) return a.dstOffset < b.dstOffset;
                  return a.srcOffset < b.srcOffset;
              });
    size_t out = startIdx;
    for (size_t i = startIdx + 1; i < ops.size(); ++i) {
        CopyBufferRegionOp& cur = ops[out];
        const CopyBufferRegionOp& next = ops[i];
        if (cur.src == next.src && cur.dst == next.dst) {
            if (cur.srcOffset == next.srcOffset && cur.dstOffset == next.dstOffset &&
                cur.size == next.size) {
                continue; // duplicate slot; staging already holds the latest descriptor
            }
            if (cur.dstOffset + cur.size == next.dstOffset &&
                cur.srcOffset + cur.size == next.srcOffset) {
                cur.size += next.size;
                continue;
            }
        }
        ++out;
        if (out != i) ops[out] = next;
    }
    ops.resize(out + 1);
}

int pollCompletedStaticCopiesLocked() {
    if (!gScene.initialized) return 0;
    if (gScene.pendingSectionCount.load(std::memory_order_acquire) == 0) {
        return 0;
    }

    const uint64_t completed = gScene.asyncCopyQueueActive
        ? completedCopyFenceValue()
        : gScene.completedSyntheticCopyFence.load(std::memory_order_acquire);

    if (completed == UINT64_MAX) {
        return 0;
    }

    int activated = 0;
    auto it = gScene.pendingSections.begin();
    while (it != gScene.pendingSections.end()) {
        if (it->copyFence <= completed) {
            const bool isExt = (it->targetMode == 1);
            writeSectionDescToStagingLocked(it->sectionSlot, it->desc176, /*forceInvalid=*/false, isExt);
            if (!isExt && it->sectionSlot < gScene.maxSections &&
                gScene.sectionValidFlags[it->sectionSlot] == 0) {
                gScene.sectionValidFlags[it->sectionSlot] = 1;
                gScene.validSectionCount.fetch_add(1, std::memory_order_relaxed);
            }
            ++activated;
            it = gScene.pendingSections.erase(it);
        } else {
            ++it;
        }
    }
    gScene.pendingSectionCount.store(
        static_cast<uint32_t>(gScene.pendingSections.size()), std::memory_order_release);
    return activated;
}

int pollCompletedStaticCopies() {
    if (!gScene.initialized) return 0;
    // Lock-free fast path when nothing is waiting on a copy fence.
    if (gScene.pendingSectionCount.load(std::memory_order_acquire) == 0) {
        return 0;
    }

    TimedLockGuard lock(gScene.pendingMutex, kMtxScenePending);
    return pollCompletedStaticCopiesLocked();
}

void flushPendingStaticCopies(CommandContext* ctx) {
    if (!gScene.initialized || !ctx || !ctx->commandList) return;
    const gpu_terrain::ActiveTargetInfo target = gpu_terrain::getActiveTargetInfo();
    if (!target.ready || !target.sectionBuffer) return;

    TimedLockGuard lock(gScene.pendingMutex, kMtxScenePending);
    pollCompletedStaticCopiesLocked();
    if (gScene.extDirtySectionSlots.empty() || !gScene.sectionStagingPtr || !gScene.sectionStaging) {
        return;
    }

    gScene.extCopyScratch.clear();
    gScene.extMetaScratch.clear();
    gScene.extCopyScratch.reserve(gScene.extDirtySectionSlots.size());
    gScene.extMetaScratch.reserve(gScene.extDirtySectionSlots.size());

    for (uint32_t slot : gScene.extDirtySectionSlots) {
        if (slot >= gScene.maxSections || slot >= target.maxSections) continue;
        const uint8_t* src = gScene.sectionStagingPtr + static_cast<size_t>(slot) * kSectionDescBytes;
        uint32_t descFlags = 0;
        uint32_t transQuads = 0;
        std::memcpy(&descFlags, src + kSectionDescFlagsOffset, sizeof(descFlags));
        std::memcpy(&transQuads, src + kSectionDescTransQuadsOffset, sizeof(transQuads));

        gpu_terrain::ExternalSectionMeta m{};
        m.sectionSlot = slot;
        m.valid = (descFlags & gpu_terrain::kSectionFlagValid) ? 1u : 0u;
        m.hasTranslucent = (m.valid &&
            (descFlags & gpu_terrain::kSectionFlagHasTranslucent) &&
            transQuads > 0u) ? 1u : 0u;
        gScene.extMetaScratch.push_back(m);

        CopyBufferRegionOp c{};
        c.src = gScene.sectionStaging.Get();
        c.srcOffset = static_cast<UINT64>(slot) * kSectionDescBytes;
        c.dst = target.sectionBuffer;
        c.dstOffset = c.srcOffset;
        c.size = kSectionDescBytes;
        gScene.extCopyScratch.push_back(c);
    }
    gScene.extDirtySectionSlots.clear();
    coalesceContiguousCopies(gScene.extCopyScratch, 0);

    if (!gScene.extCopyScratch.empty()) {
        gpu_terrain::flushExternalCopies(
            ctx,
            gScene.extCopyScratch.data(), gScene.extCopyScratch.size(),
            /*touchVerts=*/false, /*touchSecs=*/true,
            gScene.extMetaScratch.data(), gScene.extMetaScratch.size());
    }
}

}  // namespace dx12mc::scene
