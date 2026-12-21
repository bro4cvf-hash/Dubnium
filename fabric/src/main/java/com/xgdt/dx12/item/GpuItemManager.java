package com.xgdt.dx12.item;

import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuItemsNative;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import java.util.List;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4fc;

/**
 * Per-frame zero-allocation collector and dispatcher for GPU-driven instanced item rendering.
 *
 * <p>Binary layouts (little-endian):
 * <ul>
 *   <li>{@code GpuItemInstance} (80B): {@code float m00..m23 (48B @0); int tintColor (4B @48); int lightOverlay (4B @52); int flags (4B @56); int baseIndex (4B @60); int indexCount (4B @64); int baseVertex (4B @68); int _pad[2] (8B @72);}</li>
 *   <li>{@code GpuItemFrameUniforms} (256B): {@code float viewProj[16] (64B @0); float lightDir0[4] (16B @64); float lightDir1[4] (16B @80); float glintTransform[4] (16B @96); float alphaCutoff (4B @112); int flags (4B @116); int _pad[2] (8B @120); int _reserved[32] (128B @128);}</li>
 * </ul>
 */
public final class GpuItemManager {
    public static final int PASS_OPAQUE = 0;
    public static final int PASS_SOLID = PASS_OPAQUE;
    public static final int PASS_CUTOUT = 1;
    public static final int PASS_TRANSLUCENT = 2;
    public static final int PASS_GLINT = 3;
    public static final int PASS_COUNT = 4;

    public static final int FLAG_CUTOUT_DISCARD = 1;
    public static final int FLAG_NO_BACKFACE_CULL = 1 << 1;
    public static final int FLAG_TRANSLUCENT = 1 << 2;
    public static final int FLAG_GLINT = 1 << 3;

    // Frame uniform flags (MUST match native kFrameFlag*)
    public static final int FRAME_FLAG_FLIP_Y = 1;
    public static final int FRAME_FLAG_REVERSE_Z = 1 << 1;

    public static final int INSTANCE_BYTES = 80;
    public static final int FRAME_UNIFORMS_BYTES = 256;
    public static final int MAX_ATLASES = 4;

    public static final Identifier ENCHANTED_GLINT_ITEM =
        Identifier.withDefaultNamespace("textures/misc/enchanted_glint_item.png");

    private static final GpuItemManager INSTANCE = new GpuItemManager();

    public static GpuItemManager getInstance() {
        return INSTANCE;
    }

    private final GpuItemBuffers buffers = new GpuItemBuffers();
    private final GpuItemGeometryCache geometryCache = new GpuItemGeometryCache();

    private boolean initAttempted = false;
    private boolean initialized = false;
    private boolean inFrame = false;
    private boolean dirtyUploads = false;

    // Frame lighting / glint / alpha defaults (updated via setters).
    private float l0x = 0.2f, l0y = 1.0f, l0z = -0.7f;
    private float l1x = -0.2f, l1y = 1.0f, l1z = 0.7f;
    private float alphaCutoff = 0.1f;
    private float glintOffsetX = 0.0f, glintOffsetY = 0.0f;
    private float glintScaleX = 1.0f, glintScaleY = 1.0f;
    private boolean glintTransformExplicit = false;

    private GpuItemManager() {}

    public boolean ensureInitialized() {
        if (this.initialized) {
            return Dx12GpuItemsNative.isAvailable();
        }
        if (this.initAttempted) {
            return false;
        }
        if (!GpuItemConfig.shouldUseGpuItems()
                || !Dx12GpuItemsNative.isLibraryLoaded()
                || Dx12Device.sharedEncoder() == null) {
            return false;
        }
        this.initAttempted = true;
        try {
            boolean ok = Dx12GpuItemsNative.init(
                GpuItemConfig.MAX_ARENA_VERTICES,
                GpuItemConfig.MAX_ARENA_INDICES,
                GpuItemConfig.MAX_INSTANCES
            );
            this.initialized = ok;
            return ok;
        } catch (UnsatisfiedLinkError ignored) {
            return false;
        }
    }

    public void setFrameLighting(float d0x, float d0y, float d0z, float d1x, float d1y, float d1z) {
        this.l0x = d0x;
        this.l0y = d0y;
        this.l0z = d0z;
        this.l1x = d1x;
        this.l1y = d1y;
        this.l1z = d1z;
    }

    public void setAlphaCutoff(float cutoff) {
        this.alphaCutoff = cutoff;
    }

    public void setGlintTransform(float ox, float oy, float sx, float sy) {
        this.glintOffsetX = ox;
        this.glintOffsetY = oy;
        this.glintScaleX = sx;
        this.glintScaleY = sy;
        this.glintTransformExplicit = true;
    }

    public void markDirtyUploads() {
        this.dirtyUploads = true;
    }

    /**
     * Returns {@code true} if arena mesh uploads still need to flush outside an active render pass.
     */
    public boolean hasPendingUploads() {
        return this.dirtyUploads;
    }

    /**
     * Clears the pending upload flag after {@code Dx12FrameGraph.runPrologueIfNeeded} has executed
     * {@code gpu_items::flushUploads} outside a render pass.
     */
    public void onPrologueUploadsFlushed() {
        this.dirtyUploads = false;
    }

    public boolean isInFrame() {
        return this.inFrame;
    }

    public void beginFrame() {
        this.buffers.clearBuckets();
        this.inFrame = true;
        if (this.initialized && Dx12GpuItemsNative.isAvailable()) {
            Dx12GpuItemsNative.beginFrame();
        }
    }

    /**
     * Captures a baked item submit using {@link GpuItemGeometryCache}.
     *
     * @return {@code true} if captured, {@code false} to fall back seamlessly.
     */
    public boolean tryCaptureSubmit(Matrix4fc pose, List<BakedQuad> quads, int[] tintLayers,
                                    int lightCoords, int overlayCoords,
                                    ItemStackRenderState.FoilType foilType) {
        if (!this.inFrame || pose == null || quads == null || quads.isEmpty()) {
            return false;
        }
        if (!GpuItemConfig.shouldUseGpuItems() || !ensureInitialized()) {
            return false;
        }
        GpuItemGeometryCache.BakedItem baked = this.geometryCache.getOrBake(quads);
        if (baked == null || !baked.hasGeometry || baked.atlasLocation == null) {
            return false;
        }
        if (this.geometryCache.consumeDirtyUploads()) {
            this.dirtyUploads = true;
        }
        int tintColor = (tintLayers != null && tintLayers.length > 0) ? tintLayers[0] : 0xFFFFFFFF;
        int pass;
        int flags;
        if (baked.hasTranslucency) {
            pass = PASS_TRANSLUCENT;
            flags = FLAG_TRANSLUCENT | FLAG_NO_BACKFACE_CULL;
        } else {
            pass = PASS_CUTOUT;
            flags = FLAG_CUTOUT_DISCARD | FLAG_NO_BACKFACE_CULL;
        }
        boolean ok = tryCaptureSubmit(pose, baked.atlasLocation, pass,
            baked.baseVertex, baked.baseIndex, baked.indexCount,
            tintColor, lightCoords, overlayCoords, flags);
        if (!ok) {
            return false;
        }
        if (foilType != null && foilType != ItemStackRenderState.FoilType.NONE) {
            tryCaptureSubmit(pose, ENCHANTED_GLINT_ITEM, PASS_GLINT,
                baked.baseVertex, baked.baseIndex, baked.indexCount,
                tintColor, lightCoords, overlayCoords, flags | FLAG_GLINT);
        }
        return true;
    }

    /**
     * Captures a single item mesh instance, deriving the render pass from {@code flags}.
     *
     * @return {@code true} if captured, {@code false} to fall back seamlessly.
     */
    public boolean tryCaptureSubmit(Matrix4fc pose, Identifier atlasLocation,
                                    int baseVertex, int baseIndex, int indexCount,
                                    int tintColor, int lightCoords, int overlayCoords,
                                    int flags) {
        int pass;
        if ((flags & FLAG_GLINT) != 0) {
            pass = PASS_GLINT;
        } else if ((flags & FLAG_TRANSLUCENT) != 0) {
            pass = PASS_TRANSLUCENT;
        } else if ((flags & (FLAG_CUTOUT_DISCARD | FLAG_NO_BACKFACE_CULL)) != 0) {
            pass = PASS_CUTOUT;
        } else {
            pass = PASS_OPAQUE;
        }
        return tryCaptureSubmit(pose, atlasLocation, pass, baseVertex, baseIndex, indexCount,
            tintColor, lightCoords, overlayCoords, flags);
    }

    /**
     * Captures a single item mesh instance into its atlas bucket and explicit render pass buffer.
     *
     * @return {@code true} if captured, {@code false} to fall back seamlessly.
     */
    public boolean tryCaptureSubmit(Matrix4fc pose, Identifier atlasLocation, int pass,
                                    int baseVertex, int baseIndex, int indexCount,
                                    int tintColor, int lightCoords, int overlayCoords,
                                    int flags) {
        if (!this.inFrame || pose == null || atlasLocation == null || indexCount <= 0
                || pass < 0 || pass >= PASS_COUNT) {
            return false;
        }
        if (!GpuItemConfig.shouldUseGpuItems() || !ensureInitialized()) {
            return false;
        }
        return this.buffers.writeInstance(pose, atlasLocation, pass, baseVertex, baseIndex, indexCount,
            tintColor, lightCoords, overlayCoords, flags);
    }

    /**
     * Flushes any pending arena mesh uploads and writes per-frame uniforms.
     * MUST be called <b>OUTSIDE</b> an active render pass (emits COPY_DEST barriers).
     */
    public boolean prepareDraw(long cmdCtx, Matrix4fc viewProj, boolean flipY) {
        if (!this.initialized || cmdCtx == 0L || viewProj == null || !Dx12GpuItemsNative.isAvailable()) {
            return false;
        }
        if (this.dirtyUploads) {
            this.dirtyUploads = false;
            if (!Dx12GpuItemsNative.flushUploads(cmdCtx)) {
                return false;
            }
        }
        // MC 26.2 + DirectXmod renders the world with Reverse-Z (near=1.0, far=0.0).
        int frameFlags = FRAME_FLAG_REVERSE_Z | (flipY ? FRAME_FLAG_FLIP_Y : 0);
        this.buffers.writeFrameUniforms(viewProj, frameFlags, this.l0x, this.l0y, this.l0z,
            this.l1x, this.l1y, this.l1z, this.alphaCutoff, this.glintTransformExplicit,
            this.glintOffsetX, this.glintOffsetY, this.glintScaleX, this.glintScaleY);
        return Dx12GpuItemsNative.setFrameUniforms(cmdCtx, this.buffers.frameUniforms, 0);
    }

    /**
     * Dispatches captured instances for a single pass across all atlas buckets and resets their counts.
     * Safe to call <b>INSIDE</b> an active render pass (no COPY_DEST barriers).
     */
    public void renderCapturedPass(long cmdCtx, int pass, TextureManager texMgr,
                                   long lightmapViewHandle, boolean hasDepth, boolean flipY,
                                   int width, int height) {
        if (pass < 0 || pass >= PASS_COUNT) return;
        int total = this.buffers.getPassCount(pass);
        if (total <= 0) return;
        if (!this.initialized || cmdCtx == 0L || texMgr == null || !Dx12GpuItemsNative.isAvailable()) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ITEMS, 0, total, 0L);
            this.buffers.clearPass(pass);
            return;
        }
        this.buffers.flushPass(cmdCtx, pass, texMgr, lightmapViewHandle, hasDepth, flipY, width, height);
    }

    /**
     * Dispatches captured instances for a single pass using a pre-resolved atlas view handle.
     * Safe to call <b>INSIDE</b> an active render pass (no COPY_DEST barriers).
     */
    public void renderCapturedPass(long cmdCtx, int pass, Identifier atlasLocation, long atlasViewHandle,
                                   long lightmapViewHandle, boolean hasDepth, boolean flipY,
                                   int width, int height) {
        if (pass < 0 || pass >= PASS_COUNT || atlasLocation == null) {
            return;
        }
        GpuItemBuffers.AtlasBucket bucket = this.buffers.findBucket(atlasLocation);
        if (bucket == null) {
            return;
        }
        int count = bucket.passCounts[pass];
        if (count <= 0) {
            return;
        }
        if (!this.initialized || cmdCtx == 0L || atlasViewHandle == 0L || !Dx12GpuItemsNative.isAvailable()) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ITEMS, 0, count, 0L);
            bucket.clearPass(pass);
            return;
        }

        boolean ok = Dx12GpuItemsNative.renderPass(
            cmdCtx, pass, bucket.passBuffers[pass], 0, count,
            atlasViewHandle, lightmapViewHandle, hasDepth, flipY, width, height);
        if (ok) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ITEMS, count, 0, (long) count * INSTANCE_BYTES);
        } else {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ITEMS, 0, count, 0L);
        }
        bucket.clearPass(pass);
    }

    public int getSolidCount() { return this.buffers.getPassCount(PASS_OPAQUE); }
    public int getCutoutCount() { return this.buffers.getPassCount(PASS_CUTOUT); }
    public int getTranslucentCount() { return this.buffers.getPassCount(PASS_TRANSLUCENT); }
    public int getGlintCount() { return this.buffers.getPassCount(PASS_GLINT); }

    public void clearAll() {
        this.buffers.clearBuckets();
        this.dirtyUploads = false;
        this.inFrame = false;
    }

    public void shutdown() {
        clearAll();
        this.geometryCache.clear();
        if (this.initialized && Dx12GpuItemsNative.isLibraryLoaded()) {
            try {
                Dx12GpuItemsNative.shutdown();
            } catch (UnsatisfiedLinkError ignored) {}
        }
        this.initialized = false;
        this.initAttempted = false;
        this.inFrame = false;
    }

    public static void shutdownIfInitialized() {
        if (INSTANCE.initialized) {
            INSTANCE.shutdown();
        }
    }
}
