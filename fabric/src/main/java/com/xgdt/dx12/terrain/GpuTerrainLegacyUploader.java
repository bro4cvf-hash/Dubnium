package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import com.xgdt.dx12.dx12.Dx12RenderProf;

/**
 * Legacy per-section upload path (fallback when {@code dx12_scene} batched slab upload is unavailable).
 */
final class GpuTerrainLegacyUploader {
    private GpuTerrainLegacyUploader() {}

    static void drainStagedUploadsLegacy(
            long cmdCtx,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController,
            GpuTerrainEmaBudget uploadBudget) {
        boolean anyDirty = false;
        if (!queue.deferredRemoveNodes.isEmpty()) {
            for (int i = 0; i < queue.deferredRemoveNodes.size(); i++) {
                long node = queue.deferredRemoveNodes.getLong(i);
                state.residentFlagsByNode.remove(node);
                GpuTerrainSectionEntry removed = state.sections.remove(node);
                if (removed != null) {
                    state.freeEntry(removed, fadeController, queue);
                    state.residencyEpoch++;
                    anyDirty = true;
                }
            }
            queue.deferredRemoveNodes.clear();
        }

        // Smooth time-sliced upload budgeting: steady state uses uploadBudget directly,
        // while cold-start / Hi-Z reset uses a bounded ramp (hard-capped at 1.5 ms / 16 ops)
        // so world load or resets never trigger a 10+ ms 0.1% low spike.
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
                try {
                    if (applyUpload(op, state, queue, fadeController)) {
                        anyDirty = true;
                        uploaded++;
                    }
                } finally {
                    queue.recycleOp(op);
                }
                if (uploaded >= maxUploads
                        || (uploaded > 0 && (System.nanoTime() - startNs) >= budgetNs)) {
                    break;
                }
            }
        } finally {
            queue.clearPriorityWindow(priorityIdx);
        }

        if (anyDirty) {
            Dx12GpuTerrainNative.flushUploads(cmdCtx);
            state.hizDirty = true;
            state.hizValidForPrevDepth = false;
        }
    }

    static boolean applyUpload(
            GpuTerrainPendingOp op,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController) {
        GpuTerrainSectionEntry entry = state.sections.get(op.sectionNode);
        boolean isNew = false;
        int prevMask = 0;
        if (entry == null) {
            int slot = state.allocSlot();
            if (slot < 0) {
                return false;
            }
            entry = queue.acquireSectionEntry(slot);
            isNew = true;
        } else {
            prevMask = entry.coversTranslucent
                    ? (GpuTerrainConstants.RESIDENT_OPAQUE | GpuTerrainConstants.RESIDENT_TRANSLUCENT)
                    : GpuTerrainConstants.RESIDENT_OPAQUE;
            state.freeArena(entry);
        }

        int solidBytes = op.solidVertCount * op.stride;
        int cutoutBytes = op.cutoutVertCount * op.stride;

        int solidStart = -1;
        if (op.solidVertCount > 0) {
            solidStart = Dx12GpuTerrainNative.allocVertices(op.solidVertCount);
            if (solidStart < 0 || !Dx12GpuTerrainNative.uploadVertices(op.payload, 0, solidStart, op.solidVertCount)) {
                if (solidStart >= 0) Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                rollbackFailedUpload(op.sectionNode, isNew, entry, state, queue, fadeController);
                return false;
            }
        }

        int cutoutStart = -1;
        if (op.cutoutVertCount > 0) {
            cutoutStart = Dx12GpuTerrainNative.allocVertices(op.cutoutVertCount);
            if (cutoutStart < 0 || !Dx12GpuTerrainNative.uploadVertices(op.payload, solidBytes, cutoutStart, op.cutoutVertCount)) {
                if (cutoutStart >= 0) Dx12GpuTerrainNative.freeVertices(cutoutStart, op.cutoutVertCount);
                if (solidStart >= 0) Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                rollbackFailedUpload(op.sectionNode, isNew, entry, state, queue, fadeController);
                return false;
            }
        }

        int translucentStart = -1;
        if (op.translucentVertCount > 0) {
            translucentStart = Dx12GpuTerrainNative.allocVertices(op.translucentVertCount);
            if (translucentStart < 0 || !Dx12GpuTerrainNative.uploadVertices(
                    op.payload, solidBytes + cutoutBytes, translucentStart, op.translucentVertCount)) {
                if (translucentStart >= 0) Dx12GpuTerrainNative.freeVertices(translucentStart, op.translucentVertCount);
                if (cutoutStart >= 0) Dx12GpuTerrainNative.freeVertices(cutoutStart, op.cutoutVertCount);
                if (solidStart >= 0) Dx12GpuTerrainNative.freeVertices(solidStart, op.solidVertCount);
                rollbackFailedUpload(op.sectionNode, isNew, entry, state, queue, fadeController);
                return false;
            }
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

        GpuTerrainFrameUniforms.fillSectionDescriptor(
                state.descStaging, op, solidStart, cutoutStart, translucentStart, translucentQuadCount, fadeBits);

        if (!Dx12GpuTerrainNative.updateSection(entry.slot, state.descStaging, 0)) {
            rollbackFailedUpload(op.sectionNode, isNew, entry, state, queue, fadeController);
            return false;
        }
        fadeController.applyPostUploadFade(entry, startFade, state.descStaging);
        state.updateResidencyAfterUpload(op.sectionNode, entry, isNew, coversTranslucent, prevMask);
        if (translucentQuadCount > 0) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_TRANSLUCENT, 1, 0,
                    (long) op.translucentVertCount * op.stride);
        }
        return true;
    }

    private static void rollbackFailedUpload(
            long sectionNode,
            boolean isNew,
            GpuTerrainSectionEntry entry,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController) {
        if (!isNew) {
            state.sections.remove(sectionNode);
            state.residentFlagsByNode.remove(sectionNode);
            state.residencyEpoch++;
        }
        state.freeEntry(entry, fadeController, queue);
    }
}
