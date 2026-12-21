// Static terrain copy submission (internal arena & active gpu_terrain target) for dx12_scene.

#include "dx12_scene_internal.h"

#include "dx12_device.h"

#include <algorithm>
#include <cstring>

namespace dx12mc::scene {

uint64_t submitStaticTerrainCopies(int slabSlot,
                                   int sectionOpCount, const SceneSectionOp* sectionOps,
                                   int copyOpCount, const SceneCopyOp* copyOps) {
    if (!gScene.initialized) return 0;
    if (slabSlot < 0 || slabSlot >= static_cast<int>(kSceneFrameSlots)) {
        setError("submitStaticTerrainCopies: invalid slabSlot");
        return 0;
    }

    const uint64_t slabBase = static_cast<uint64_t>(slabSlot) * kSceneStaticSlabSlotBytes;
    uint64_t copyFence = 0;
    const bool useCopyQueue = isCopyQueueEnabled();
    gScene.asyncCopyQueueActive = useCopyQueue;

    if (copyOpCount > 0 && copyOps) {
        if (useCopyQueue) {
            std::vector<CopyBufferRegionOp> batch;
            batch.reserve(static_cast<size_t>(copyOpCount));
            for (int i = 0; i < copyOpCount; ++i) {
                const SceneCopyOp& op = copyOps[i];
                if (op.sizeBytes == 0) continue;
                if (op.srcOffset + op.sizeBytes > kSceneStaticSlabSlotBytes ||
                    op.dstOffset + op.sizeBytes > gScene.vertexArenaBytes) {
                    continue;
                }
                CopyBufferRegionOp c{};
                c.src = gScene.staticUploadSlab.Get();
                c.srcOffset = slabBase + op.srcOffset;
                c.dst = gScene.vertexArena.Get();
                c.dstOffset = op.dstOffset;
                c.size = op.sizeBytes;
                batch.push_back(c);
            }
            if (!batch.empty()) {
                copyFence = submitCopyQueueBatch(batch.data(), batch.size());
                if (copyFence > 0) {
                    gScene.lastCopyFence.store(copyFence, std::memory_order_release);
                }
            }
        } else {
            // Safe fallback: queue inline copies to execute during next executeFrameGraph prologue.
            copyFence = gScene.syntheticCopyFenceSeq.fetch_add(1, std::memory_order_relaxed);
            std::lock_guard<std::mutex> lock(gScene.pendingMutex);
            for (int i = 0; i < copyOpCount; ++i) {
                const SceneCopyOp& op = copyOps[i];
                if (op.sizeBytes == 0) continue;
                if (op.srcOffset + op.sizeBytes > kSceneStaticSlabSlotBytes ||
                    op.dstOffset + op.sizeBytes > gScene.vertexArenaBytes) {
                    continue;
                }
                PendingInlineCopy p{};
                p.syntheticFence = copyFence;
                p.srcOffset = slabBase + op.srcOffset;
                p.dstOffset = op.dstOffset;
                p.sizeBytes = op.sizeBytes;
                gScene.pendingInlineCopies.push_back(p);
            }
            gScene.hasPendingFrameWork.store(true, std::memory_order_release);
            gScene.lastCopyFence.store(copyFence, std::memory_order_release);
        }
    }

    if (sectionOpCount > 0 && sectionOps) {
        std::lock_guard<std::mutex> lock(gScene.pendingMutex);
        for (int i = 0; i < sectionOpCount; ++i) {
            const SceneSectionOp& s = sectionOps[i];
            if (s.sectionSlot >= gScene.maxSections) continue;

            // Force kSectionFlagValid OFF until the copy fence signals (zero holes!).
            writeSectionDescToStagingLocked(s.sectionSlot, s.desc176, /*forceInvalid=*/true);

            // Track valid count transition if section was previously valid.
            if (gScene.sectionValidFlags[s.sectionSlot] != 0) {
                gScene.sectionValidFlags[s.sectionSlot] = 0;
                gScene.validSectionCount.fetch_sub(1, std::memory_order_relaxed);
            }

            if (copyFence == 0) {
                // No copy required for this section op — activate immediately.
                writeSectionDescToStagingLocked(s.sectionSlot, s.desc176, /*forceInvalid=*/false);
                if (gScene.sectionValidFlags[s.sectionSlot] == 0) {
                    gScene.sectionValidFlags[s.sectionSlot] = 1;
                    gScene.validSectionCount.fetch_add(1, std::memory_order_relaxed);
                }
            } else {
                PendingSectionEntry entry{};
                entry.copyFence = copyFence;
                entry.sectionSlot = s.sectionSlot;
                std::memcpy(entry.desc176, s.desc176, kSectionDescBytes);
                gScene.pendingSections.push_back(entry);
            }
        }
        gScene.pendingSectionCount.store(
            static_cast<uint32_t>(gScene.pendingSections.size()), std::memory_order_release);
    }

    return copyFence;
}

uint64_t submitStaticTerrainCopiesToActiveTerrain(CommandContext* ctx,
                                                  int slabSlot,
                                                  int sectionOpCount,
                                                  const SceneSectionOp* sectionOps,
                                                  int copyOpCount,
                                                  const SceneCopyOp* copyOps) {
    if (!gScene.initialized || !ctx || !ctx->commandList) return 0;
    if (slabSlot < 0 || slabSlot >= static_cast<int>(kSceneFrameSlots)) {
        setError("submitStaticTerrainCopiesToActiveTerrain: invalid slabSlot");
        return 0;
    }

    const gpu_terrain::ActiveTargetInfo target = gpu_terrain::getActiveTargetInfo();
    if (!target.ready || !target.vertexArena || !target.sectionBuffer) {
        setError("submitStaticTerrainCopiesToActiveTerrain: active gpu_terrain target not ready");
        return 0;
    }

    const uint64_t slabBase = static_cast<uint64_t>(slabSlot) * kSceneStaticSlabSlotBytes;
    const bool useCopyQueue = isCopyQueueEnabled();
    gScene.asyncCopyQueueActive = useCopyQueue;

    if (!useCopyQueue) {
        // Default non-ReBAR path: inline CopyBufferRegion on ctx->commandList into
        // dx12_gpu_terrain's active vertexArena + sectionBuffer with 1 batched barrier pair.
        bool touchVerts = false;
        bool touchSecs = false;
        {
            std::lock_guard<std::mutex> lock(gScene.pendingMutex);
            gScene.extCopyScratch.clear();
            gScene.extMetaScratch.clear();

            if (copyOpCount > 0 && copyOps && gScene.staticUploadSlab) {
                gScene.extCopyScratch.reserve(
                    static_cast<size_t>(copyOpCount) + static_cast<size_t>(std::max(0, sectionOpCount)));
                for (int i = 0; i < copyOpCount; ++i) {
                    const SceneCopyOp& op = copyOps[i];
                    if (op.sizeBytes == 0) continue;
                    if (op.srcOffset + op.sizeBytes > kSceneStaticSlabSlotBytes ||
                        op.dstOffset + op.sizeBytes > target.vertexArenaBytes) {
                        continue;
                    }
                    CopyBufferRegionOp c{};
                    c.src = gScene.staticUploadSlab.Get();
                    c.srcOffset = slabBase + op.srcOffset;
                    c.dst = target.vertexArena;
                    c.dstOffset = op.dstOffset;
                    c.size = op.sizeBytes;
                    gScene.extCopyScratch.push_back(c);
                    touchVerts = true;
                }
            }

            if (sectionOpCount > 0 && sectionOps && gScene.sectionStagingPtr && gScene.sectionStaging) {
                const size_t secCopyStart = gScene.extCopyScratch.size();
                gScene.extMetaScratch.reserve(static_cast<size_t>(sectionOpCount));
                for (int i = 0; i < sectionOpCount; ++i) {
                    const SceneSectionOp& s = sectionOps[i];
                    if (s.sectionSlot >= gScene.maxSections || s.sectionSlot >= target.maxSections) {
                        continue;
                    }
                    uint8_t* dst = gScene.sectionStagingPtr
                        + static_cast<size_t>(s.sectionSlot) * kSectionDescBytes;
                    std::memcpy(dst, s.desc176, kSectionDescBytes);

                    uint32_t descFlags = 0;
                    uint32_t transQuads = 0;
                    std::memcpy(&descFlags, s.desc176 + kSectionDescFlagsOffset, sizeof(descFlags));
                    std::memcpy(&transQuads, s.desc176 + kSectionDescTransQuadsOffset, sizeof(transQuads));

                    gpu_terrain::ExternalSectionMeta m{};
                    m.sectionSlot = s.sectionSlot;
                    m.valid = (descFlags & gpu_terrain::kSectionFlagValid) ? 1u : 0u;
                    m.hasTranslucent = (m.valid &&
                        (descFlags & gpu_terrain::kSectionFlagHasTranslucent) &&
                        transQuads > 0u) ? 1u : 0u;
                    gScene.extMetaScratch.push_back(m);

                    CopyBufferRegionOp c{};
                    c.src = gScene.sectionStaging.Get();
                    c.srcOffset = static_cast<UINT64>(s.sectionSlot) * kSectionDescBytes;
                    c.dst = target.sectionBuffer;
                    c.dstOffset = c.srcOffset;
                    c.size = kSectionDescBytes;
                    gScene.extCopyScratch.push_back(c);
                    touchSecs = true;
                }
                coalesceContiguousCopies(gScene.extCopyScratch, secCopyStart);
            }

            if (!gScene.extCopyScratch.empty()) {
                gpu_terrain::flushExternalCopies(
                    ctx,
                    gScene.extCopyScratch.data(), gScene.extCopyScratch.size(),
                    touchVerts, touchSecs,
                    gScene.extMetaScratch.data(), gScene.extMetaScratch.size());
            }
        }
        return 0;
    }

    // Async COPY queue path (DX12_COPY_QUEUE=1): keep kSectionFlagValid OFF until
    // completedCopyFenceValue() >= copyFence, then promote via flushPendingStaticCopies(ctx).
    uint64_t copyFence = 0;
    if (copyOpCount > 0 && copyOps && gScene.staticUploadSlab) {
        std::vector<CopyBufferRegionOp> batch;
        batch.reserve(static_cast<size_t>(copyOpCount));
        for (int i = 0; i < copyOpCount; ++i) {
            const SceneCopyOp& op = copyOps[i];
            if (op.sizeBytes == 0) continue;
            if (op.srcOffset + op.sizeBytes > kSceneStaticSlabSlotBytes ||
                op.dstOffset + op.sizeBytes > target.vertexArenaBytes) {
                continue;
            }
            CopyBufferRegionOp c{};
            c.src = gScene.staticUploadSlab.Get();
            c.srcOffset = slabBase + op.srcOffset;
            c.dst = target.vertexArena;
            c.dstOffset = op.dstOffset;
            c.size = op.sizeBytes;
            batch.push_back(c);
        }
        if (!batch.empty()) {
            copyFence = submitCopyQueueBatch(batch.data(), batch.size());
            if (copyFence > 0) {
                gScene.lastCopyFence.store(copyFence, std::memory_order_release);
            }
        }
    }

    if (sectionOpCount > 0 && sectionOps && gScene.sectionStagingPtr && gScene.sectionStaging) {
        std::lock_guard<std::mutex> lock(gScene.pendingMutex);
        gScene.extCopyScratch.clear();
        gScene.extMetaScratch.clear();
        gScene.extCopyScratch.reserve(static_cast<size_t>(sectionOpCount));
        gScene.extMetaScratch.reserve(static_cast<size_t>(sectionOpCount));

        for (int i = 0; i < sectionOpCount; ++i) {
            const SceneSectionOp& s = sectionOps[i];
            if (s.sectionSlot >= gScene.maxSections || s.sectionSlot >= target.maxSections) {
                continue;
            }
            uint32_t descFlags = 0;
            uint32_t transQuads = 0;
            std::memcpy(&descFlags, s.desc176 + kSectionDescFlagsOffset, sizeof(descFlags));
            std::memcpy(&transQuads, s.desc176 + kSectionDescTransQuadsOffset, sizeof(transQuads));
            const bool wantValid = (descFlags & gpu_terrain::kSectionFlagValid) != 0u;

            uint8_t* dst = gScene.sectionStagingPtr
                + static_cast<size_t>(s.sectionSlot) * kSectionDescBytes;
            std::memcpy(dst, s.desc176, kSectionDescBytes);

            if (wantValid && copyFence > 0) {
                // Force kSectionFlagValid OFF immediately; promote once copyFence signals.
                uint32_t masked = descFlags & ~gpu_terrain::kSectionFlagValid;
                std::memcpy(dst + kSectionDescFlagsOffset, &masked, sizeof(masked));

                PendingSectionEntry entry{};
                entry.copyFence = copyFence;
                entry.sectionSlot = s.sectionSlot;
                entry.targetMode = 1;
                std::memcpy(entry.desc176, s.desc176, kSectionDescBytes);
                gScene.pendingSections.push_back(entry);

                gpu_terrain::ExternalSectionMeta m{};
                m.sectionSlot = s.sectionSlot;
                m.valid = 0u;
                m.hasTranslucent = 0u;
                gScene.extMetaScratch.push_back(m);
            } else {
                gpu_terrain::ExternalSectionMeta m{};
                m.sectionSlot = s.sectionSlot;
                m.valid = wantValid ? 1u : 0u;
                m.hasTranslucent = (wantValid &&
                    (descFlags & gpu_terrain::kSectionFlagHasTranslucent) &&
                    transQuads > 0u) ? 1u : 0u;
                gScene.extMetaScratch.push_back(m);
            }

            CopyBufferRegionOp c{};
            c.src = gScene.sectionStaging.Get();
            c.srcOffset = static_cast<UINT64>(s.sectionSlot) * kSectionDescBytes;
            c.dst = target.sectionBuffer;
            c.dstOffset = c.srcOffset;
            c.size = kSectionDescBytes;
            gScene.extCopyScratch.push_back(c);
        }

        gScene.pendingSectionCount.store(
            static_cast<uint32_t>(gScene.pendingSections.size()), std::memory_order_release);
        coalesceContiguousCopies(gScene.extCopyScratch, 0);

        if (!gScene.extCopyScratch.empty()) {
            gpu_terrain::flushExternalCopies(
                ctx,
                gScene.extCopyScratch.data(), gScene.extCopyScratch.size(),
                /*touchVerts=*/false, /*touchSecs=*/true,
                gScene.extMetaScratch.data(), gScene.extMetaScratch.size());
        }
    }

    return copyFence;
}

}  // namespace dx12mc::scene
