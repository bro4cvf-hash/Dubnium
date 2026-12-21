package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.dx12.Dx12Scene;
import java.lang.foreign.MemorySegment;

/**
 * Stages a single section upload into {@link Dx12Scene}'s static upload slab and descriptor op array.
 */
final class GpuTerrainSceneBatchStager {
    private GpuTerrainSceneBatchStager() {}

    static final class BatchedCounts {
        int secOpCount;
        int copyOpCount;
    }

    static BatchedCounts stageUploadBatched(
            GpuTerrainPendingOp op,
            GpuTerrainSceneUploader uploader,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController,
            MemorySegment slabSeg,
            long slabBase,
            int secOpCount,
            int copyOpCount,
            int solidBytes,
            int cutoutBytes,
            int transBytes,
            int alignedSolid,
            int alignedCutout,
            int alignedTrans,
            boolean asyncCopyQueue) {
        GpuTerrainSectionEntry existing = state.sections.get(op.sectionNode);
        boolean isNew = (existing == null);
        int prevMask = 0;
        GpuTerrainSectionEntry entry;
        GpuTerrainSectionEntry oldEntryToFree = null;

        if (isNew) {
            int slot = state.allocSlot();
            if (slot < 0) {
                return null;
            }
            entry = queue.acquireSectionEntry(slot);
        } else if (asyncCopyQueue) {
            // Keep existing section resident until async COPY queue fence signals (zero holes).
            prevMask = existing.coversTranslucent
                    ? (GpuTerrainConstants.RESIDENT_OPAQUE | GpuTerrainConstants.RESIDENT_TRANSLUCENT)
                    : GpuTerrainConstants.RESIDENT_OPAQUE;
            entry = queue.acquireSectionEntry(existing.slot);
            oldEntryToFree = existing;
        } else {
            entry = existing;
            prevMask = entry.coversTranslucent
                    ? (GpuTerrainConstants.RESIDENT_OPAQUE | GpuTerrainConstants.RESIDENT_TRANSLUCENT)
                    : GpuTerrainConstants.RESIDENT_OPAQUE;
            state.freeArena(entry);
        }

        int solidStart = -1;
        if (op.solidVertCount > 0) {
            solidStart = Dx12GpuTerrainNative.allocVertices(op.solidVertCount);
            if (solidStart < 0) {
                rollbackAlloc(op.sectionNode, isNew, asyncCopyQueue, entry, state, queue, fadeController);
                return null;
            }
        }

        int cutoutStart = -1;
        if (op.cutoutVertCount > 0) {
            cutoutStart = Dx12GpuTerrainNative.allocVertices(op.cutoutVertCount);
            if (cutoutStart < 0) {
                if (solidStart >= 0) Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                rollbackAlloc(op.sectionNode, isNew, asyncCopyQueue, entry, state, queue, fadeController);
                return null;
            }
        }

        int translucentStart = -1;
        if (op.translucentVertCount > 0) {
            translucentStart = Dx12GpuTerrainNative.allocVertices(op.translucentVertCount);
            if (translucentStart < 0) {
                if (cutoutStart >= 0) Dx12GpuTerrainNative.freeVertices(cutoutStart, op.cutoutVertCount);
                if (solidStart >= 0) Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                rollbackAlloc(op.sectionNode, isNew, asyncCopyQueue, entry, state, queue, fadeController);
                return null;
            }
        }

        MemorySegment srcSeg = (op.payload != null && (solidBytes + cutoutBytes + transBytes) > 0)
                ? MemorySegment.ofBuffer(op.payload)
                : null;
        if (op.solidVertCount > 0 && srcSeg != null) {
            long srcSlabOff = uploader.sceneSlabCursor;
            MemorySegment.copy(srcSeg, 0L, slabSeg, slabBase + srcSlabOff, solidBytes);
            Dx12Scene.writeCopyOp(uploader.sceneCopyOpsSeg, copyOpCount++, srcSlabOff, (long) solidStart * op.stride, solidBytes);
            uploader.sceneSlabCursor += alignedSolid;
        }
        if (op.cutoutVertCount > 0 && srcSeg != null) {
            long srcSlabOff = uploader.sceneSlabCursor;
            MemorySegment.copy(srcSeg, solidBytes, slabSeg, slabBase + srcSlabOff, cutoutBytes);
            Dx12Scene.writeCopyOp(uploader.sceneCopyOpsSeg, copyOpCount++, srcSlabOff, (long) cutoutStart * op.stride, cutoutBytes);
            uploader.sceneSlabCursor += alignedCutout;
        }
        if (op.translucentVertCount > 0 && srcSeg != null) {
            long srcSlabOff = uploader.sceneSlabCursor;
            MemorySegment.copy(srcSeg, (long) solidBytes + cutoutBytes, slabSeg, slabBase + srcSlabOff, transBytes);
            Dx12Scene.writeCopyOp(uploader.sceneCopyOpsSeg, copyOpCount++, srcSlabOff, (long) translucentStart * op.stride, transBytes);
            uploader.sceneSlabCursor += alignedTrans;
        }

        entry.solidVertexStart = solidStart;
        entry.solidVertexCount = op.solidVertCount;
        entry.cutoutVertexStart = cutoutStart;
        entry.cutoutVertexCount = op.cutoutVertCount;
        entry.translucentVertexStart = translucentStart;
        entry.translucentVertexCount = op.translucentVertCount;
        boolean coversTranslucent = op.translucentVertCount > 0
                || (!op.hasTranslucent && GpuTerrainConfig.shouldUseGpuWater());
        entry.coversTranslucent = coversTranslucent;

        int translucentQuadCount = op.translucentVertCount >>> 2;
        boolean startFade = isNew && GpuTerrainConstants.isTerrainFadeInEnabled();
        int fadeBits = startFade
                ? 0
                : (entry.inFadingList ? entry.lastFadeBits : GpuTerrainConstants.FADE_ONE_BITS);

        int flags = GpuTerrainFrameUniforms.fillSectionDescriptor(
                state.descStaging, op, solidStart, cutoutStart, translucentStart, translucentQuadCount, fadeBits);
        int sBase = solidStart >= 0 ? solidStart : 0;

        Dx12Scene.writeSectionOp(uploader.sceneSectionOpsSeg, secOpCount, entry.slot, flags, sBase, null);
        long dstDescOff = (long) secOpCount * Dx12Scene.SECTION_OP_BYTES + 16L;
        MemorySegment.copy(state.descStagingSeg, 0L, uploader.sceneSectionOpsSeg, dstDescOff, Dx12Scene.SECTION_DESC_BYTES);
        secOpCount++;

        if (asyncCopyQueue) {
            GpuTerrainSectionEntry.PendingAsyncSection pa = new GpuTerrainSectionEntry.PendingAsyncSection();
            pa.sectionNode = op.sectionNode;
            pa.entry = entry;
            pa.oldEntryToFree = oldEntryToFree;
            pa.isNew = isNew;
            pa.prevMask = prevMask;
            pa.translucentVertCount = op.translucentVertCount;
            pa.coversTranslucent = coversTranslucent;
            pa.startFade = startFade;
            if (startFade || entry.inFadingList) {
                fadeController.captureFadeDesc(entry, state.descStaging);
            }
            uploader.pendingAsyncSections.add(pa);
        } else {
            fadeController.applyPostUploadFade(entry, startFade, state.descStaging);
            state.updateResidencyAfterUpload(op.sectionNode, entry, isNew, coversTranslucent, prevMask);
            if (translucentQuadCount > 0) {
                Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_TRANSLUCENT, 1, 0,
                        (long) op.translucentVertCount * op.stride);
            }
        }

        BatchedCounts counts = uploader.batchedCountsScratch;
        counts.secOpCount = secOpCount;
        counts.copyOpCount = copyOpCount;
        return counts;
    }

    private static void rollbackAlloc(
            long sectionNode,
            boolean isNew,
            boolean asyncCopyQueue,
            GpuTerrainSectionEntry entry,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController) {
        if (!isNew && !asyncCopyQueue) {
            state.sections.remove(sectionNode);
            state.residentFlagsByNode.remove(sectionNode);
            state.residencyEpoch++;
            state.freeEntry(entry, fadeController, queue);
        } else if (isNew) {
            state.freeEntry(entry, fadeController, queue);
        } else {
            queue.recycleSectionEntry(entry);
        }
    }
}
