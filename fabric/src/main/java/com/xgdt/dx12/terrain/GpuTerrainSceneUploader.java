package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import com.xgdt.dx12.dx12.Dx12Scene;
import com.xgdt.dx12.dx12.Dx12SceneNative;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns {@link Dx12Scene} batched static upload slab state, draining staged uploads
 * into copy/section op arrays and promoting async copy-queue completions.
 */
final class GpuTerrainSceneUploader {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    Dx12Scene scene;
    boolean sceneUploadDisabled = false;
    ByteBuffer sceneSectionOpsBuf;
    MemorySegment sceneSectionOpsSeg;
    ByteBuffer sceneCopyOpsBuf;
    MemorySegment sceneCopyOpsSeg;
    final byte[] sceneZeroDesc = new byte[Dx12Scene.SECTION_DESC_BYTES];
    int sceneSlabSlot = 0;
    int sceneSlabCursor = 0;
    boolean sceneSlabAdvancedThisFrame = false;
    final ArrayList<GpuTerrainSectionEntry.PendingAsyncSection> pendingAsyncSections = new ArrayList<>();
    final GpuTerrainSceneBatchStager.BatchedCounts batchedCountsScratch =
            new GpuTerrainSceneBatchStager.BatchedCounts();

    void initSceneBatchUploader(int arenaVerts, int cfgMaxSections, boolean cfgUse20B) {
        if (!GpuTerrainConstants.SCENE_TERRAIN_UPLOAD || sceneUploadDisabled) {
            return;
        }
        try {
            if (!Dx12SceneNative.isLoaded()) {
                return;
            }
            Dx12Scene s = new Dx12Scene();
            if (!s.initNative(arenaVerts, cfgMaxSections, 65536, cfgUse20B)) {
                LOGGER.error("Dx12Scene initNative failed (arenaVerts={}, maxSections={}, use20B={}); disabling batched slab upload",
                        arenaVerts, cfgMaxSections, cfgUse20B);
                sceneUploadDisabled = true;
                return;
            }
            int expectedStride = cfgUse20B ? 20 : 16;
            int actualStride = Dx12SceneNative.getVertexStrideBytes();
            if (actualStride != expectedStride) {
                LOGGER.error("Dx12Scene vertex stride mismatch (expected={}, actual={}); disabling batched slab upload",
                        expectedStride, actualStride);
                s.shutdown();
                sceneUploadDisabled = true;
                return;
            }
            this.scene = s;
            ensureSceneOpCapacity(64, 128);
            this.sceneSlabSlot = 0;
            this.sceneSlabCursor = 0;
            this.sceneSlabAdvancedThisFrame = false;
        } catch (UnsatisfiedLinkError e) {
            LOGGER.error("Dx12Scene native symbol missing; disabling batched slab upload: {}", e.toString());
            sceneUploadDisabled = true;
            this.scene = null;
        } catch (Throwable t) {
            LOGGER.error("Dx12Scene init threw; disabling batched slab upload", t);
            sceneUploadDisabled = true;
            this.scene = null;
        }
    }

    void ensureSceneOpCapacity(int minSectionOps, int minCopyOps) {
        int secNeedBytes = minSectionOps * Dx12Scene.SECTION_OP_BYTES;
        if (sceneSectionOpsBuf == null || sceneSectionOpsBuf.capacity() < secNeedBytes) {
            int newCap = Math.max(secNeedBytes,
                    sceneSectionOpsBuf != null ? sceneSectionOpsBuf.capacity() * 2 : 64 * Dx12Scene.SECTION_OP_BYTES);
            sceneSectionOpsBuf = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
            sceneSectionOpsSeg = MemorySegment.ofBuffer(sceneSectionOpsBuf);
        }
        int copyNeedBytes = minCopyOps * Dx12Scene.COPY_OP_BYTES;
        if (sceneCopyOpsBuf == null || sceneCopyOpsBuf.capacity() < copyNeedBytes) {
            int newCap = Math.max(copyNeedBytes,
                    sceneCopyOpsBuf != null ? sceneCopyOpsBuf.capacity() * 2 : 128 * Dx12Scene.COPY_OP_BYTES);
            sceneCopyOpsBuf = ByteBuffer.allocateDirect(newCap).order(ByteOrder.LITTLE_ENDIAN);
            sceneCopyOpsSeg = MemorySegment.ofBuffer(sceneCopyOpsBuf);
        }
    }

    boolean canUseSceneBatch() {
        return GpuTerrainConstants.SCENE_TERRAIN_UPLOAD && !sceneUploadDisabled && scene != null && scene.isReady();
    }

    void resetForClear() {
        pendingAsyncSections.clear();
        sceneSlabCursor = 0;
        sceneSlabAdvancedThisFrame = false;
    }

    void shutdownSceneOnly() {
        if (this.scene != null) {
            try { this.scene.shutdown(); } catch (Throwable ignored) {}
            this.scene = null;
        }
    }

    void shutdown() {
        resetForClear();
        shutdownSceneOnly();
        sceneUploadDisabled = false;
    }

    void drainStagedUploadsBatched(
            long cmdCtx,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController,
            GpuTerrainEmaBudget uploadBudget) {
        final boolean asyncCopyQueue = Dx12SceneNative.isAsyncCopyQueueActive();
        final int expectedStride = state.use20ByteVerts ? 20 : 16;
        final int slabSlotBytes = scene.getStaticSlabSlotBytes();
        if (!sceneSlabAdvancedThisFrame) {
            sceneSlabSlot = (sceneSlabSlot + 1) & (Dx12Scene.FRAME_SLOTS - 1);
            sceneSlabCursor = 0;
            sceneSlabAdvancedThisFrame = true;
        }
        final long slabBase = scene.getStaticSlabSlotBase(sceneSlabSlot);
        final MemorySegment slabSeg = scene.getStaticSlab();

        int secOpCount = 0;
        int copyOpCount = 0;
        int asyncStartIdx = pendingAsyncSections.size();
        boolean anyDirty = false;
        boolean needLegacyFlush = false;

        if (!queue.deferredRemoveNodes.isEmpty()) {
            ensureSceneOpCapacity(secOpCount + queue.deferredRemoveNodes.size(), copyOpCount);
            for (int i = 0; i < queue.deferredRemoveNodes.size(); i++) {
                long node = queue.deferredRemoveNodes.getLong(i);
                state.residentFlagsByNode.remove(node);
                GpuTerrainSectionEntry removed = state.sections.remove(node);
                if (removed != null) {
                    int slot = removed.slot;
                    state.freeEntryNoNativeRemove(removed, fadeController, queue);
                    Dx12Scene.writeSectionOp(sceneSectionOpsSeg, secOpCount++, slot, 0, 0, sceneZeroDesc);
                    state.residencyEpoch++;
                    anyDirty = true;
                }
            }
            queue.deferredRemoveNodes.clear();
        }

        boolean coldRamp = (state.highWaterSlot == 0 || !state.hizBuiltOnce);
        long startNs = System.nanoTime();
        long baseBudgetNs = uploadBudget.getBudgetNs();
        int baseMaxUploads = uploadBudget.getMaxUploads();
        long budgetNs = coldRamp
                ? Math.min(Math.max(baseBudgetNs * 2L, 1_000_000L), 1_500_000L)
                : baseBudgetNs;
        int maxUploads = coldRamp
                ? Math.min(Math.max(baseMaxUploads * 2, 8), 16)
                : baseMaxUploads;
        int uploaded = 0;
        int bytesUploadedThisFrame = 0;
        final int maxUploadBytes = GpuTerrainConstants.MAX_UPLOAD_BYTES_PER_FRAME;

        boolean prioritize = Double.isFinite(state.prevCamX)
                && Double.isFinite(state.prevCamY)
                && Double.isFinite(state.prevCamZ)
                && queue.stagedCount > maxUploads;
        int priorityIdx = 0;
        int priorityCount = 0;
        if (prioritize) {
            int camSecX = (int) Math.floor(state.prevCamX / 16.0);
            int camSecY = (int) Math.floor(state.prevCamY / 16.0);
            int camSecZ = (int) Math.floor(state.prevCamZ / 16.0);
            priorityCount = queue.buildPriorityWindow(camSecX, camSecY, camSecZ, maxUploads);
        }

        try {
            while (queue.stagedCount > 0) {
                GpuTerrainPendingOp op;
                if (priorityIdx < priorityCount) {
                    op = queue.priorityWindowOps[priorityIdx];
                    queue.priorityWindowOps[priorityIdx] = null;
                    priorityIdx++;
                    queue.unlinkStaged(op);
                } else {
                    op = queue.pollStagedHead();
                }
                if (op == null) {
                    break;
                }
                if (queue.stagedByNode.get(op.sectionNode) == op) {
                    queue.stagedByNode.remove(op.sectionNode);
                }
                boolean recycleOp = true;
                try {
                    int solidBytes = op.solidVertCount * op.stride;
                    int cutoutBytes = op.cutoutVertCount * op.stride;
                    int transBytes = op.translucentVertCount * op.stride;
                    int alignedSolid = (solidBytes + 15) & ~15;
                    int alignedCutout = (cutoutBytes + 15) & ~15;
                    int alignedTrans = (transBytes + 15) & ~15;
                    int totalAligned = alignedSolid + alignedCutout + alignedTrans;
                    boolean payloadOk = (totalAligned == 0)
                            || (op.payload != null && op.payload.capacity() >= solidBytes + cutoutBytes + transBytes);
                    boolean canUseSlab = op.stride == expectedStride && payloadOk && totalAligned <= slabSlotBytes;
                    if (canUseSlab && sceneSlabCursor > slabSlotBytes - totalAligned) {
                        // Slab slot full for this frame: defer op intact instead of synchronous legacy fallback.
                        queue.stagedByNode.put(op.sectionNode, op);
                        queue.appendStaged(op);
                        recycleOp = false;
                        break;
                    }
                    if (!canUseSlab) {
                        if (GpuTerrainLegacyUploader.applyUpload(op, state, queue, fadeController)) {
                            anyDirty = true;
                            needLegacyFlush = true;
                            uploaded++;
                            bytesUploadedThisFrame += solidBytes + cutoutBytes + transBytes;
                        }
                    } else {
                        ensureSceneOpCapacity(secOpCount + 1, copyOpCount + 3);
                        GpuTerrainSceneBatchStager.BatchedCounts bc = GpuTerrainSceneBatchStager.stageUploadBatched(
                                op, this, state, queue, fadeController, slabSeg, slabBase,
                                secOpCount, copyOpCount, solidBytes, cutoutBytes, transBytes,
                                alignedSolid, alignedCutout, alignedTrans, asyncCopyQueue);
                        if (bc != null) {
                            secOpCount = bc.secOpCount;
                            copyOpCount = bc.copyOpCount;
                            anyDirty = true;
                            uploaded++;
                            bytesUploadedThisFrame += totalAligned;
                        }
                    }
                } finally {
                    if (recycleOp) {
                        queue.recycleOp(op);
                    }
                }
                if (uploaded >= maxUploads
                        || (uploaded > 0 && (bytesUploadedThisFrame >= maxUploadBytes
                                || (System.nanoTime() - startNs) >= budgetNs))) {
                    break;
                }
            }
        } finally {
            queue.clearPriorityWindow(priorityIdx);
        }

        if (secOpCount > 0 || copyOpCount > 0) {
            try {
                long copyFence = Dx12SceneNative.submitStaticTerrainCopiesToActiveTerrain(
                        cmdCtx, sceneSlabSlot, secOpCount, sceneSectionOpsBuf, copyOpCount, sceneCopyOpsBuf);
                if (copyFence > 0L && pendingAsyncSections.size() > asyncStartIdx) {
                    for (int i = asyncStartIdx; i < pendingAsyncSections.size(); i++) {
                        pendingAsyncSections.get(i).copyFence = copyFence;
                    }
                } else if (copyFence == 0L && pendingAsyncSections.size() > asyncStartIdx) {
                    // Synchronous/immediate promotion fallback (e.g. copy queue returned 0).
                    for (int i = asyncStartIdx; i < pendingAsyncSections.size(); i++) {
                        commitPendingAsyncSection(pendingAsyncSections.get(i), state, queue, fadeController);
                    }
                    pendingAsyncSections.subList(asyncStartIdx, pendingAsyncSections.size()).clear();
                }
            } catch (UnsatisfiedLinkError e) {
                sceneUploadDisabled = true;
            }
        }
        if (needLegacyFlush) {
            Dx12GpuTerrainNative.flushUploads(cmdCtx);
        }
        if (anyDirty) {
            state.hizDirty = true;
            state.hizValidForPrevDepth = false;
        }
    }

    void pollAndPromoteAsyncSections(
            long cmdCtx,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController) {
        Dx12SceneNative.flushPendingStaticCopies(cmdCtx);
        long completed = Dx12SceneNative.getCompletedCopyFence();
        if (completed == -1L) {
            return;
        }
        boolean anyPromoted = false;
        for (int i = pendingAsyncSections.size() - 1; i >= 0; i--) {
            GpuTerrainSectionEntry.PendingAsyncSection pa = pendingAsyncSections.get(i);
            if (pa.copyFence <= completed) {
                commitPendingAsyncSection(pa, state, queue, fadeController);
                int last = pendingAsyncSections.size() - 1;
                if (i != last) {
                    pendingAsyncSections.set(i, pendingAsyncSections.get(last));
                }
                pendingAsyncSections.remove(last);
                anyPromoted = true;
            }
        }
        if (anyPromoted) {
            state.hizDirty = true;
            state.hizValidForPrevDepth = false;
        }
    }

    private void commitPendingAsyncSection(
            GpuTerrainSectionEntry.PendingAsyncSection pa,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController) {
        GpuTerrainSectionEntry entry = pa.entry;
        if (pa.oldEntryToFree != null) {
            if (pa.oldEntryToFree.inFadingList) {
                fadeController.removeFadingEntry(pa.oldEntryToFree);
            }
            state.freeArena(pa.oldEntryToFree);
            queue.recycleSectionEntry(pa.oldEntryToFree);
        }
        if (pa.startFade) {
            entry.fadeStartNs = System.nanoTime();
            entry.lastFadeBits = 0;
            fadeController.addFading(entry);
        } else if (!entry.inFadingList) {
            entry.fadeStartNs = 0L;
            entry.lastFadeBits = GpuTerrainConstants.FADE_ONE_BITS;
        }
        entry.coversTranslucent = pa.coversTranslucent;
        state.sections.put(pa.sectionNode, entry);
        state.residentFlagsByNode.put(pa.sectionNode,
                pa.coversTranslucent ? GpuTerrainConstants.BOXED_RESIDENT_FULL : GpuTerrainConstants.BOXED_RESIDENT_OPAQUE);
        int newMask = pa.coversTranslucent
                ? (GpuTerrainConstants.RESIDENT_OPAQUE | GpuTerrainConstants.RESIDENT_TRANSLUCENT)
                : GpuTerrainConstants.RESIDENT_OPAQUE;
        if (pa.isNew || newMask != pa.prevMask) {
            state.residencyEpoch++;
        }
    }
}
