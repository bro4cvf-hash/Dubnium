package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import java.nio.ByteBuffer;

/**
 * Coordinates the GPU-driven D3D12 terrain engine lifecycle, async section
 * upload queue, arena allocations, frame uniforms, Hi-Z culling, and rendering.
 *
 * <p>Thread safety:
 * <ul>
 *   <li>{@link #uploadSection}, {@link #removeSection}, and {@link #clearAll}
 *       are lock-free and safe to call from MC chunk compiler/upload threads.</li>
 *   <li>{@link #flushAndCull}, {@link #renderPass}, {@link #renderFrame}, and
 *       {@link #shutdown} must be called on the render thread.</li>
 * </ul>
 */
public final class GpuTerrainManager {
    public static final int PASS_SOLID = GpuTerrainConstants.PASS_SOLID;
    public static final int PASS_CUTOUT = GpuTerrainConstants.PASS_CUTOUT;
    public static final int PASS_TRANSLUCENT = GpuTerrainConstants.PASS_TRANSLUCENT;

    public static final int RESIDENT_OPAQUE = GpuTerrainConstants.RESIDENT_OPAQUE;
    public static final int RESIDENT_TRANSLUCENT = GpuTerrainConstants.RESIDENT_TRANSLUCENT;

    public static final int UPLOAD_OPAQUE = GpuTerrainConstants.UPLOAD_OPAQUE;
    public static final int UPLOAD_TRANSLUCENT = GpuTerrainConstants.UPLOAD_TRANSLUCENT;

    static final int FRAME_FLAG_ENABLE_RGSS = GpuTerrainConstants.FRAME_FLAG_ENABLE_RGSS;
    static final int FRAME_FLAG_ENABLE_FADE_IN = GpuTerrainConstants.FRAME_FLAG_ENABLE_FADE_IN;
    static final long FADE_IN_DURATION_NS = GpuTerrainConstants.FADE_IN_DURATION_NS;
    static final int FADE_ONE_BITS = GpuTerrainConstants.FADE_ONE_BITS;

    private static final GpuTerrainManager INSTANCE = new GpuTerrainManager();

    private final GpuTerrainUploadQueue queue = new GpuTerrainUploadQueue();
    private final GpuTerrainResidencyState state = new GpuTerrainResidencyState();
    private final GpuTerrainFadeController fadeController = new GpuTerrainFadeController();
    private final GpuTerrainFrameUniforms uniforms = new GpuTerrainFrameUniforms();
    private final GpuTerrainSceneUploader sceneUploader = new GpuTerrainSceneUploader();
    private final GpuTerrainEmaBudget uploadBudget = new GpuTerrainEmaBudget(
            GpuTerrainConstants.MAX_UPLOAD_BUDGET_NS,
            GpuTerrainConstants.MAX_UPLOADS_PER_FRAME,
            GpuTerrainConstants.TARGET_FPS,
            GpuTerrainConstants.ADAPTIVE_UPLOAD_BUDGET);

    private GpuTerrainManager() {}

    public static GpuTerrainManager getInstance() { return INSTANCE; }

    /** Lazily initializes the native GPU-driven terrain engine. Returns {@code true} if ready. */
    public boolean ensureInitialized() {
        return GpuTerrainLifecycle.ensureInitialized(state, sceneUploader);
    }

    public boolean isSceneUploadDisabled() { return sceneUploader.sceneUploadDisabled; }
    public boolean isSceneUploadActive() { return sceneUploader.canUseSceneBatch(); }

    /** Returns {@code true} iff GPU-driven terrain is initialized, native-ready, and enabled (cached volatile read, zero JNI). */
    public boolean isActive() { return state.activeCached; }

    /** Refreshes the cached {@link #isActive()} flag against config and native readiness. Render thread only. */
    boolean refreshActive() {
        boolean active = state.initialized
                && Dx12Device.sharedEncoder() != null
                && GpuTerrainConfig.shouldUseGpuTerrain()
                && Dx12GpuTerrainNative.isReady();
        state.activeCached = active;
        return active;
    }

    /** Returns {@code true} when resident VRAM uploads should still drain (e.g. native Iris shadows). */
    boolean canUploadForShadows() {
        return state.initialized
                && Dx12Device.sharedEncoder() != null
                && GpuTerrainConfig.shouldUploadGpuTerrain()
                && Dx12GpuTerrainNative.isReady();
    }

    /** Shuts down the singleton if initialization was ever attempted. Safe to call during device teardown. */
    public static void shutdownIfInitialized() {
        if (INSTANCE.state.initialized || INSTANCE.state.initAttempted) {
            INSTANCE.shutdown();
        }
    }

    /** Requests clearing all GPU-resident sections if the singleton is initialized. */
    public static void clearAllIfInitialized() {
        if (INSTANCE.state.initialized) {
            INSTANCE.clearAll();
        }
    }

    public boolean isSectionResident(long sectionNode) { return state.sections.containsKey(sectionNode); }

    public boolean hasTranslucentResident(long sectionNode) {
        GpuTerrainSectionEntry entry = state.sections.get(sectionNode);
        return entry != null && entry.coversTranslucent;
    }

    /**
     * Zero-alloc render-thread lookup returning {@code 0} if not resident,
     * {@link #RESIDENT_OPAQUE} if SOLID/CUTOUT are GPU-resident, and
     * {@link #RESIDENT_TRANSLUCENT} additionally if TRANSLUCENT is either GPU-resident
     * or absent (when GPU water is enabled).
     */
    public int getSectionResidentMask(long sectionNode) {
        GpuTerrainSectionEntry entry = state.sections.get(sectionNode);
        if (entry == null) {
            return 0;
        }
        return entry.coversTranslucent ? (RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT) : RESIDENT_OPAQUE;
    }

    public boolean isGraphCullEnabled() { return GpuTerrainConfig.isGraphCullEnabled(); }
    public void beginGraphVis() { state.graphVis.begin(state.highWaterSlot); }
    public void finishGraphVis() { state.graphVis.finish(); }
    public void invalidateGraphVis() { state.graphVis.invalidate(); }

    /** Combined residency mask lookup + graph-vis bit mark (single hash lookup). */
    public int getResidentMaskAndMarkGraphVis(long sectionNode) {
        GpuTerrainSectionEntry entry = state.sections.get(sectionNode);
        if (entry == null) {
            return 0;
        }
        state.graphVis.markSlot(entry.slot);
        return entry.coversTranslucent ? (RESIDENT_OPAQUE | RESIDENT_TRANSLUCENT) : RESIDENT_OPAQUE;
    }

    /** Lock-free residency query safe to call from chunk compiler worker threads. */
    public int getResidentFlagsAsync(long sectionNode) {
        Integer flags = state.residentFlagsByNode.get(sectionNode);
        return flags != null ? flags : 0;
    }

    public int getMaxSectionSlot() { return state.highWaterSlot; }
    public int getResidencyEpoch() { return state.residencyEpoch; }
    public int getActiveSectionCount() { return state.initialized ? Dx12GpuTerrainNative.getActiveSectionCount() : 0; }
    public int getArenaUsedVertices() { return state.initialized ? Dx12GpuTerrainNative.getArenaUsedVertices() : 0; }
    public int getArenaCapacityVertices() { return state.initialized ? Dx12GpuTerrainNative.getArenaCapacityVertices() : 0; }
    public boolean isUse20ByteVerts() { return state.initialized ? state.use20ByteVerts : GpuTerrainConfig.use20ByteVerts(); }
    public boolean needsTwoPhaseHiZ() { return state.useTwoPhaseThisFrame; }
    public String getLastError() { return state.initialized ? GpuTerrainConstants.safeLastError() : state.lastInitError; }

    public boolean uploadSection(
            long sectionNode, int secX, int secY, int secZ,
            ByteBuffer solidVb, int solidVertCount, ByteBuffer cutoutVb, int cutoutVertCount,
            boolean hasTranslucent) {
        return uploadSection(sectionNode, secX, secY, secZ,
                solidVb, solidVertCount, cutoutVb, cutoutVertCount, hasTranslucent, null, 0);
    }

    public boolean uploadSection(
            long sectionNode, int secX, int secY, int secZ,
            ByteBuffer solidVb, int solidVertCount, ByteBuffer cutoutVb, int cutoutVertCount,
            boolean hasTranslucent, ByteBuffer translucentVb, int translucentVertCount) {
        return uploadSectionMask(sectionNode, secX, secY, secZ,
                solidVb, solidVertCount, cutoutVb, cutoutVertCount,
                hasTranslucent, translucentVb, translucentVertCount) != 0;
    }

    public int uploadSectionMask(
            long sectionNode, int secX, int secY, int secZ,
            ByteBuffer solidVb, int solidVertCount, ByteBuffer cutoutVb, int cutoutVertCount,
            boolean hasTranslucent, ByteBuffer translucentVb, int translucentVertCount) {
        return GpuTerrainUploadBuilder.uploadSectionMask(this, state, queue,
                sectionNode, secX, secY, secZ,
                solidVb, solidVertCount, cutoutVb, cutoutVertCount,
                hasTranslucent, translucentVb, translucentVertCount);
    }

    public boolean uploadDirectSection(
            long sectionNode, int secX, int secY, int secZ,
            DirectTerrainMesher.DirectSectionBuilder builder) {
        return GpuTerrainUploadBuilder.uploadDirectSection(this, queue, sectionNode, secX, secY, secZ, builder);
    }

    /** Enqueues removal of a section. Safe to call from any thread. */
    public void removeSection(long sectionNode) {
        state.residentFlagsByNode.remove(sectionNode);
        queue.pendingOps.add(queue.acquireRemoveOp(sectionNode));
    }

    /** Enqueues a full reset of all resident GPU terrain sections (dimension change / disconnect). */
    public void clearAll() {
        state.residentFlagsByNode.clear();
        queue.clearRequested.set(true);
    }

    /** Snapshots pending section uploads/removals on the render thread before {@code prepareChunkRenders}. */
    public boolean beginPrepareFrame() {
        return GpuTerrainLifecycle.beginPrepareFrame(this, state, queue, fadeController, sceneUploader, uploadBudget);
    }

    void consumeClearIfRequested() {
        if (queue.clearRequested.getAndSet(false)) {
            GpuTerrainLifecycle.clearAllOnRenderThread(state, queue, fadeController, sceneUploader);
        }
    }

    public boolean flushAndCull(
            long cmdCtx, org.joml.Matrix4fc viewProj, double camX, double camY, double camZ,
            float nearPlane, float farPlane, float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd, long depthTexHandle, boolean flipY, int width, int height) {
        return flushAndCull(cmdCtx, viewProj, camX, camY, camZ, nearPlane, farPlane,
                fogR, fogG, fogB, fogA, fogStart, fogEnd, depthTexHandle, flipY, width, height, true);
    }

    public boolean flushAndCull(
            long cmdCtx, org.joml.Matrix4fc viewProj, double camX, double camY, double camZ,
            float nearPlane, float farPlane, float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd, long depthTexHandle, boolean flipY, int width, int height,
            boolean allowTwoPhase) {
        return GpuTerrainCullRenderer.flushAndCull(this, state, fadeController, uniforms,
                cmdCtx, viewProj, camX, camY, camZ, nearPlane, farPlane,
                fogR, fogG, fogB, fogA, fogStart, fogEnd, depthTexHandle, flipY, width, height, allowTwoPhase);
    }

    public void renderPass(long cmdCtx, int pass, long atlasViewHandle, long lightmapViewHandle,
            long samplerHandle, boolean useDepth, boolean flipY, int width, int height) {
        if (!isActive() || cmdCtx == 0L || state.highWaterSlot <= 0) return;
        Dx12GpuTerrainNative.renderPass(cmdCtx, pass, atlasViewHandle, lightmapViewHandle, samplerHandle, useDepth, flipY, width, height);
    }

    public void renderSolidAndCutout(long cmdCtx, long atlasViewHandle, long lightmapViewHandle,
            long samplerHandle, boolean useDepth, boolean flipY, int width, int height) {
        if (!isActive() || cmdCtx == 0L || state.highWaterSlot <= 0) return;
        Dx12GpuTerrainNative.renderSolidAndCutout(cmdCtx, atlasViewHandle, lightmapViewHandle, samplerHandle, useDepth, flipY, width, height);
    }

    public void renderPhase1Solid(long cmdCtx, long atlasViewHandle, long lightmapViewHandle,
            long samplerHandle, boolean useDepth, boolean flipY, int width, int height) {
        if (!isActive() || cmdCtx == 0L || state.highWaterSlot <= 0) return;
        Dx12GpuTerrainNative.renderPhase1Solid(cmdCtx, atlasViewHandle, lightmapViewHandle, samplerHandle, useDepth, flipY, width, height);
    }

    public void buildHiZAfterPhase1(long cmdCtx, long depthTexHandle, int width, int height) {
        if (!isActive() || cmdCtx == 0L || state.highWaterSlot <= 0 || depthTexHandle == 0L || width <= 0 || height <= 0) return;
        Dx12GpuTerrainNative.buildHiZ(cmdCtx, depthTexHandle, width, height);
        state.hizDirty = false;
        state.hizValidForPrevDepth = true;
    }

    public void renderPhase2SolidAndCutout(long cmdCtx, long atlasViewHandle, long lightmapViewHandle,
            long samplerHandle, boolean useDepth, boolean flipY, int width, int height) {
        if (!isActive() || cmdCtx == 0L || state.highWaterSlot <= 0) return;
        Dx12GpuTerrainNative.renderPhase2SolidAndCutout(cmdCtx, atlasViewHandle, lightmapViewHandle, samplerHandle, useDepth, flipY, width, height);
    }

    public void renderTranslucent(long cmdCtx, long atlasHandle, long lightmapHandle,
            long samplerHandle, boolean hasDepth, boolean flipY, int width, int height) {
        GpuTerrainCullRenderer.renderTranslucent(this, state, cmdCtx, atlasHandle, lightmapHandle, samplerHandle, hasDepth, flipY, width, height);
    }

    public boolean renderFrame(long cmdCtx, org.joml.Matrix4fc viewProj, double camX, double camY, double camZ,
            float nearPlane, float farPlane, float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd, long depthTexHandle, long atlasViewHandle, long lightmapViewHandle,
            long samplerHandle, boolean flipY, int width, int height) {
        if (!flushAndCull(cmdCtx, viewProj, camX, camY, camZ, nearPlane, farPlane,
                fogR, fogG, fogB, fogA, fogStart, fogEnd, depthTexHandle, flipY, width, height)) {
            return false;
        }
        renderSolidAndCutout(cmdCtx, atlasViewHandle, lightmapViewHandle, samplerHandle, true, flipY, width, height);
        return true;
    }

    /** Shuts down the native GPU-driven terrain engine and releases all tracked slots. */
    public void shutdown() {
        GpuTerrainLifecycle.shutdown(state, queue, fadeController, sceneUploader);
    }

    static int buildFeatureFrameFlags(boolean rgss, boolean fadeIn) {
        return GpuTerrainConstants.buildFeatureFrameFlags(rgss, fadeIn);
    }

    static float computeFadeFactor(long startNs, long nowNs, long durationNs) {
        return GpuTerrainConstants.computeFadeFactor(startNs, nowNs, durationNs);
    }

    static int fadeFactorToBits(float factor) {
        return GpuTerrainConstants.fadeFactorToBits(factor);
    }

    /** Thin compatibility wrapper delegating to {@link GpuTerrainEmaBudget}. */
    static final class EmaUploadBudget {
        static final double ALPHA = GpuTerrainEmaBudget.ALPHA;
        static final long MAX_DT_CLAMP_NS = GpuTerrainEmaBudget.MAX_DT_CLAMP_NS;
        static final double DEFAULT_TARGET_FPS = GpuTerrainEmaBudget.DEFAULT_TARGET_FPS;
        static final double MIN_TARGET_FPS = GpuTerrainEmaBudget.MIN_TARGET_FPS;
        static final double MAX_TARGET_FPS = GpuTerrainEmaBudget.MAX_TARGET_FPS;
        static final double MIN_BUDGET_FACTOR = GpuTerrainEmaBudget.MIN_BUDGET_FACTOR;
        static final long MIN_BUDGET_FLOOR_NS = GpuTerrainEmaBudget.MIN_BUDGET_FLOOR_NS;

        private final GpuTerrainEmaBudget delegate;

        EmaUploadBudget(long baseBudgetNs, int baseMaxUploads, double targetFps, boolean enabled) {
            this.delegate = new GpuTerrainEmaBudget(baseBudgetNs, baseMaxUploads, targetFps, enabled);
        }

        void onFrameStart(long nowNs) { delegate.onFrameStart(nowNs); }
        long getBudgetNs() { return delegate.getBudgetNs(); }
        int getMaxUploads() { return delegate.getMaxUploads(); }
        double getEmaFrameNs() { return delegate.getEmaFrameNs(); }
        long getTargetFrameNs() { return delegate.getTargetFrameNs(); }
        long getMinBudgetNs() { return delegate.getMinBudgetNs(); }
        long getMaxBudgetNs() { return delegate.getMaxBudgetNs(); }
        boolean isEnabled() { return delegate.isEnabled(); }
    }
}
