package com.xgdt.dx12.dx12;

import com.xgdt.dx12.entity.GpuEntityManager;
import com.xgdt.dx12.item.GpuItemManager;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import com.xgdt.dx12.terrain.GpuTerrainManager;
import java.util.Map;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Per-frame coordinator for DirectXmod's native-first D3D12 frame graph prologue and pass
 * boundaries.
 *
 * <p>Keeps upload flushes for terrain, entities, and items coalesced into a single native call
 * outside any active render pass so descriptor-heap switches and barriers are minimized.
 */
@Environment(EnvType.CLIENT)
public final class Dx12FrameGraph {
    public static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("dx12.frameGraph", "true"));

    private static final boolean DIAG_OVERRIDE = detectDiagOverride();

    private static boolean prologueRanThisFrame;
    private static boolean entitiesLinkFailed;
    private static boolean scenePrologueLinkFailed;

    private Dx12FrameGraph() {}

    private static boolean detectDiagOverride() {
        for (Map.Entry<String, String> entry : System.getenv().entrySet()) {
            String key = entry.getKey();
            if (key != null && key.startsWith("DX12_DIAG_") && "1".equals(entry.getValue())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isEntitiesReady() {
        if (entitiesLinkFailed || !Dx12GpuEntitiesNative.isLibraryLoaded()) {
            return false;
        }
        try {
            return Dx12GpuEntitiesNative.isReady();
        } catch (UnsatisfiedLinkError ignored) {
            entitiesLinkFailed = true;
            return false;
        }
    }

    /**
     * Resets per-frame prologue state at the start of {@code LevelRenderer.render(...)}.
     * Zero-allocation.
     */
    public static void beginLevelFrame() {
        prologueRanThisFrame = false;
    }

    /**
     * Runs the unified native upload-flush prologue at most once per level frame.
     *
     * <p>Flushes any open {@link Dx12StickyPass} before invoking native work so upload copies and
     * barriers execute outside a graphics render pass.
     */
    public static void runPrologueIfNeeded(
            Dx12CommandEncoderBackend encoder,
            long depthHandle,
            int depthW,
            int depthH,
            int maxSectionCount) {
        runPrologueIfNeeded(encoder, depthHandle, depthW, depthH, maxSectionCount, true);
    }

    /**
     * Runs the unified native upload-flush prologue at most once per level frame.
     *
     * <p>Flushes any open {@link Dx12StickyPass} before invoking native work so upload copies and
     * barriers execute outside a graphics render pass.
     *
     * @param flushTerrain {@code false} to skip {@code gpu_terrain::flushUploads} when the caller
     *                     already flushed terrain uploads earlier in the frame.
     */
    public static void runPrologueIfNeeded(
            Dx12CommandEncoderBackend encoder,
            long depthHandle,
            int depthW,
            int depthH,
            int maxSectionCount,
            boolean flushTerrain) {
        if (!ENABLED || DIAG_OVERRIDE || prologueRanThisFrame) {
            return;
        }
        if (encoder == null || encoder.dx12HasActiveRenderPass()) {
            return;
        }
        if (scenePrologueLinkFailed || !Dx12SceneNative.isLoaded()) {
            return;
        }
        if (ShaderPackManager.getInstance().isEnabled()) {
            return;
        }
        long ctx = encoder.dx12NativeHandle();
        if (ctx == 0L) {
            return;
        }

        boolean doFlushTerrain = flushTerrain && GpuTerrainManager.getInstance().isActive();
        boolean flushEntities = GpuEntityManager.getInstance().isInFrame() && isEntitiesReady();
        boolean flushItems = GpuItemManager.getInstance().isInFrame() && Dx12GpuItemsNative.isAvailable();
        if (!doFlushTerrain && !flushEntities && !flushItems) {
            return;
        }

        long safeDepth = (depthHandle != 0L && depthW > 0 && depthH > 0) ? depthHandle : 0L;
        int safeW = safeDepth != 0L ? depthW : 0;
        int safeH = safeDepth != 0L ? depthH : 0;
        int safeMaxSections = Math.max(0, maxSectionCount);

        Dx12StickyPass.flushIfOpen(encoder);
        encoder.dx12EnsureListOpen();
        prologueRanThisFrame = true;
        try {
            boolean ok = Dx12SceneNative.runPrologue(
                    ctx,
                    safeDepth,
                    safeW,
                    safeH,
                    safeMaxSections,
                    doFlushTerrain,
                    flushEntities,
                    flushItems);
            if (ok) {
                if (flushEntities) {
                    GpuEntityManager.getInstance().onPrologueUploadsFlushed();
                }
                if (flushItems) {
                    GpuItemManager.getInstance().onPrologueUploadsFlushed();
                }
                if (safeDepth != 0L || safeMaxSections > 0) {
                    encoder.dx12InvalidatePipelineCache();
                }
            }
        } catch (UnsatisfiedLinkError ignored) {
            scenePrologueLinkFailed = true;
        }
    }

    /**
     * Closes any open sticky render pass at the end of {@code LevelRenderer.render(...)} so
     * subsequent post-processing, hand, and GUI passes always start from a clean state.
     */
    public static void endLevelFrame(Dx12CommandEncoderBackend encoder) {
        Dx12StickyPass.flushIfOpen(encoder);
    }
}
