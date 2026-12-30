package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import com.xgdt.dx12.dx12.Dx12StickyPass;

/**
 * Handles lazy initialization, frame-prepare drain dispatch, full clear, and shutdown
 * for {@link GpuTerrainManager}.
 */
final class GpuTerrainLifecycle {
    private GpuTerrainLifecycle() {}

    static boolean ensureInitialized(
            GpuTerrainResidencyState state,
            GpuTerrainSceneUploader sceneUploader) {
        if (!GpuTerrainConfig.shouldUploadGpuTerrain()) {
            state.activeCached = false;
            return false;
        }
        if (state.initialized) {
            boolean ready = Dx12GpuTerrainNative.isReady();
            state.activeCached = ready && GpuTerrainConfig.shouldUseGpuTerrain();
            return ready;
        }
        if (state.initAttempted) {
            return false;
        }
        state.initAttempted = true;
        if (!Dx12GpuTerrainNative.isLibraryLoaded() || Dx12Device.sharedEncoder() == null) {
            state.lastInitError = "DX12 backend not active";
            return false;
        }

        int cfgMaxSections = GpuTerrainConfig.getMaxSections();
        int cfgArenaVerts = GpuTerrainConfig.getArenaVertexCapacity();
        boolean cfgUse20B = GpuTerrainConfig.use20ByteVerts();
        // Initialize dx12_scene FIRST so dx12_gpu_terrain::init() immediately aliases
        // its DEFAULT VRAM vertexArena & sectionBuffer (zero duplicate 128-160MB allocation).
        sceneUploader.initSceneBatchUploader(cfgArenaVerts, cfgMaxSections, cfgUse20B);

        boolean ok;
        try {
            ok = Dx12GpuTerrainNative.init(cfgArenaVerts, cfgMaxSections, cfgUse20B);
        } catch (UnsatisfiedLinkError e) {
            state.lastInitError = "Missing JNI symbol: " + e.getMessage();
            System.err.println("[dx12-terrain] " + state.lastInitError);
            sceneUploader.shutdownSceneOnly();
            return false;
        } catch (Throwable t) {
            state.lastInitError = t.getClass().getSimpleName() + ": " + t.getMessage();
            System.err.println("[dx12-terrain] init exception: " + state.lastInitError);
            sceneUploader.shutdownSceneOnly();
            return false;
        }
        if (!ok) {
            state.lastInitError = GpuTerrainConstants.safeLastError();
            System.err.println("[dx12-terrain] init failed: " + state.lastInitError);
            sceneUploader.shutdownSceneOnly();
            return false;
        }

        state.maxSections = cfgMaxSections;
        state.use20ByteVerts = cfgUse20B;
        state.freeSlots = new int[cfgMaxSections];
        state.resetFreeList(cfgMaxSections);
        state.highWaterSlot = 0;
        state.initialized = true;
        state.activeCached = GpuTerrainConfig.shouldUseGpuTerrain();
        state.resetHiZState();
        try {
            state.twoPhaseHiZSupported = Dx12GpuTerrainNative.isTwoPhaseHiZSupported();
        } catch (UnsatisfiedLinkError ignored) {
            state.twoPhaseHiZSupported = false;
        }
        state.lastInitError = "";
        System.out.println("[dx12-terrain] Initialized (maxSections=" + cfgMaxSections
                + ", arenaVerts=" + cfgArenaVerts
                + ", vertexBytes=" + (cfgUse20B ? 20 : 16)
                + ", sceneBatch=" + (sceneUploader.scene != null && sceneUploader.scene.isReady())
                + ", twoPhaseHiZ=" + state.twoPhaseHiZSupported
                + ", meshTier=" + Dx12GpuTerrainNative.getMeshShaderTier()
                + ", rtTier=" + Dx12GpuTerrainNative.getRaytracingTier() + ")");
        return true;
    }

    static boolean beginPrepareFrame(
            GpuTerrainManager mgr,
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController,
            GpuTerrainSceneUploader sceneUploader,
            GpuTerrainEmaBudget uploadBudget) {
        uploadBudget.onFrameStart(System.nanoTime());
        sceneUploader.sceneSlabAdvancedThisFrame = false;
        boolean mainActive = mgr.refreshActive();
        if (!mainActive && !mgr.canUploadForShadows()) {
            return false;
        }
        mgr.consumeClearIfRequested();
        if (!sceneUploader.pendingAsyncSections.isEmpty() && sceneUploader.canUseSceneBatch()) {
            Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
            if (encoder != null && !encoder.dx12HasActiveRenderPass()) {
                long cmdCtx = encoder.dx12NativeHandle();
                if (cmdCtx != 0L) {
                    Dx12StickyPass.flushIfOpen(encoder);
                    encoder.dx12EnsureListOpen();
                    sceneUploader.pollAndPromoteAsyncSections(cmdCtx, state, queue, fadeController);
                }
            }
        }
        queue.drainPendingIntoStaged(state.sections, state.uploadCamX, state.uploadCamY, state.uploadCamZ);
        if (queue.stagedCount > 0 || !queue.deferredRemoveNodes.isEmpty()) {
            Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
            if (encoder != null && !encoder.dx12HasActiveRenderPass()) {
                long cmdCtx = encoder.dx12NativeHandle();
                if (cmdCtx != 0L) {
                    Dx12StickyPass.flushIfOpen(encoder);
                    encoder.dx12EnsureListOpen();
                    if (sceneUploader.canUseSceneBatch()) {
                        sceneUploader.drainStagedUploadsBatched(cmdCtx, state, queue, fadeController, uploadBudget);
                    } else {
                        GpuTerrainLegacyUploader.drainStagedUploadsLegacy(cmdCtx, state, queue, fadeController, uploadBudget);
                    }
                }
            }
        }
        return mainActive;
    }

    static void shutdown(
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController,
            GpuTerrainSceneUploader sceneUploader) {
        state.activeCached = false;
        state.residentFlagsByNode.clear();
        queue.clearAllOnShutdown();
        state.sections.clear();
        fadeController.clear();
        state.freeSlots = new int[0];
        state.freeTop = 0;
        state.highWaterSlot = 0;
        state.residencyEpoch++;
        state.resetHiZState();
        state.resetUploadCamera();
        state.twoPhaseHiZSupported = false;
        if (state.initialized) {
            state.initialized = false;
            try { Dx12GpuTerrainNative.shutdown(); } catch (Throwable ignored) {}
        }
        sceneUploader.shutdown();
        state.initAttempted = false;
    }

    static void clearAllOnRenderThread(
            GpuTerrainResidencyState state,
            GpuTerrainUploadQueue queue,
            GpuTerrainFadeController fadeController,
            GpuTerrainSceneUploader sceneUploader) {
        queue.recycleStagedOps();
        for (int i = 0; i < queue.deferredRemoveNodes.size(); i++) {
            GpuTerrainSectionEntry removed = state.sections.remove(queue.deferredRemoveNodes.getLong(i));
            if (removed != null) state.freeEntry(removed, fadeController, queue);
        }
        queue.deferredRemoveNodes.clear();
        for (GpuTerrainSectionEntry entry : state.sections.values()) {
            state.freeEntry(entry, fadeController, queue);
        }
        state.sections.clear();
        fadeController.clear();
        state.residentFlagsByNode.clear();
        state.highWaterSlot = 0;
        state.residencyEpoch++;
        state.resetHiZState();
        state.resetUploadCamera();
        sceneUploader.resetForClear();
        state.resetFreeList(state.maxSections);
    }
}
