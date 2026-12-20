package com.xgdt.dx12.item;

import com.mojang.blaze3d.textures.GpuTextureView;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuItemsNative;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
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

    private static final GpuItemManager INSTANCE = new GpuItemManager();

    public static GpuItemManager getInstance() {
        return INSTANCE;
    }

    private static final class AtlasBucket {
        final Identifier atlasLocation;
        final int capacity;
        final ByteBuffer[] passBuffers = new ByteBuffer[PASS_COUNT];
        final int[] passCounts = new int[PASS_COUNT];

        AtlasBucket(Identifier atlasLocation, int maxInstances) {
            this.atlasLocation = atlasLocation;
            this.capacity = maxInstances;
            int bytes = maxInstances * INSTANCE_BYTES;
            for (int p = 0; p < PASS_COUNT; p++) {
                this.passBuffers[p] = ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN);
            }
        }

        void clearPass(int pass) {
            this.passCounts[pass] = 0;
            this.passBuffers[pass].clear();
        }

        void clearAll() {
            for (int p = 0; p < PASS_COUNT; p++) {
                this.passCounts[p] = 0;
                this.passBuffers[p].clear();
            }
        }
    }

    private final AtlasBucket[] buckets = new AtlasBucket[MAX_ATLASES];
    private int bucketCount = 0;
    private final GpuItemGeometryCache geometryCache = new GpuItemGeometryCache();

    private final ByteBuffer frameUniforms =
        ByteBuffer.allocateDirect(FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);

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
        clearBuckets();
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
            tryCaptureSubmit(pose, baked.atlasLocation, PASS_GLINT,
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
        AtlasBucket bucket = getOrCreateBucket(atlasLocation);
        if (bucket == null || bucket.passCounts[pass] >= bucket.capacity) {
            return false;
        }

        ByteBuffer dst = bucket.passBuffers[pass];
        if (dst.remaining() < INSTANCE_BYTES) {
            return false;
        }

        // Convert JOML column-major Matrix4fc to row-major 4x3 affine matrix (48B @0)
        dst.putFloat(pose.m00()).putFloat(pose.m10()).putFloat(pose.m20()).putFloat(pose.m30());
        dst.putFloat(pose.m01()).putFloat(pose.m11()).putFloat(pose.m21()).putFloat(pose.m31());
        dst.putFloat(pose.m02()).putFloat(pose.m12()).putFloat(pose.m22()).putFloat(pose.m32());
        dst.putInt(tintColor);                               // 4B @48
        dst.putInt(packLightOverlay(lightCoords, overlayCoords)); // 4B @52
        dst.putInt(flags);                                   // 4B @56
        dst.putInt(baseIndex);                               // 4B @60
        dst.putInt(indexCount);                              // 4B @64
        dst.putInt(baseVertex);                              // 4B @68
        dst.putInt(0);                                       // _pad[0] @72
        dst.putInt(0);                                       // _pad[1] @76
        bucket.passCounts[pass]++;
        return true;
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
        writeFrameUniforms(viewProj, frameFlags);
        return Dx12GpuItemsNative.setFrameUniforms(cmdCtx, this.frameUniforms, 0);
    }

    /**
     * Dispatches captured instances for a single pass across all atlas buckets and resets their counts.
     * Safe to call <b>INSIDE</b> an active render pass (no COPY_DEST barriers).
     */
    public void renderCapturedPass(long cmdCtx, int pass, TextureManager texMgr,
                                   long lightmapViewHandle, boolean hasDepth, boolean flipY,
                                   int width, int height) {
        if (pass < 0 || pass >= PASS_COUNT) {
            return;
        }
        int total = getPassCount(pass);
        if (total <= 0) {
            return;
        }
        if (!this.initialized || cmdCtx == 0L || texMgr == null || !Dx12GpuItemsNative.isAvailable()) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ITEMS, 0, total, 0L);
            clearPass(pass);
            return;
        }

        int gpuFlushed = 0;
        int fallbackFlushed = 0;
        long bytesUploaded = 0L;

        for (int i = 0; i < this.bucketCount; i++) {
            AtlasBucket bucket = this.buckets[i];
            int count = bucket.passCounts[pass];
            if (count <= 0) {
                continue;
            }
            long atlasViewHandle = resolveTextureViewHandle(texMgr, bucket.atlasLocation);
            if (atlasViewHandle == 0L) {
                fallbackFlushed += count;
                bucket.clearPass(pass);
                continue;
            }

            boolean ok = Dx12GpuItemsNative.renderPass(
                cmdCtx,
                pass,
                bucket.passBuffers[pass],
                0,
                count,
                atlasViewHandle,
                lightmapViewHandle,
                hasDepth,
                flipY,
                width,
                height
            );
            if (ok) {
                gpuFlushed += count;
                bytesUploaded += (long) count * INSTANCE_BYTES;
            } else {
                fallbackFlushed += count;
            }
            bucket.clearPass(pass);
        }

        Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ITEMS, gpuFlushed, fallbackFlushed, bytesUploaded);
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
        AtlasBucket bucket = findBucket(atlasLocation);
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
            cmdCtx,
            pass,
            bucket.passBuffers[pass],
            0,
            count,
            atlasViewHandle,
            lightmapViewHandle,
            hasDepth,
            flipY,
            width,
            height
        );
        if (ok) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ITEMS, count, 0, (long) count * INSTANCE_BYTES);
        } else {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_ITEMS, 0, count, 0L);
        }
        bucket.clearPass(pass);
    }

    public int getSolidCount() { return getPassCount(PASS_OPAQUE); }
    public int getCutoutCount() { return getPassCount(PASS_CUTOUT); }
    public int getTranslucentCount() { return getPassCount(PASS_TRANSLUCENT); }
    public int getGlintCount() { return getPassCount(PASS_GLINT); }

    public void clearAll() {
        clearBuckets();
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

    private int getPassCount(int pass) {
        int total = 0;
        for (int i = 0; i < this.bucketCount; i++) {
            total += this.buckets[i].passCounts[pass];
        }
        return total;
    }

    private void clearPass(int pass) {
        for (int i = 0; i < this.bucketCount; i++) {
            this.buckets[i].clearPass(pass);
        }
    }

    private void clearBuckets() {
        for (int i = 0; i < this.bucketCount; i++) {
            this.buckets[i].clearAll();
        }
    }

    private AtlasBucket findBucket(Identifier atlasLocation) {
        for (int i = 0; i < this.bucketCount; i++) {
            AtlasBucket b = this.buckets[i];
            if (b.atlasLocation == atlasLocation || b.atlasLocation.equals(atlasLocation)) {
                return b;
            }
        }
        return null;
    }

    private AtlasBucket getOrCreateBucket(Identifier atlasLocation) {
        AtlasBucket existing = findBucket(atlasLocation);
        if (existing != null) {
            return existing;
        }
        if (this.bucketCount >= MAX_ATLASES) {
            return null;
        }
        AtlasBucket created = new AtlasBucket(atlasLocation, GpuItemConfig.MAX_INSTANCES);
        this.buckets[this.bucketCount++] = created;
        return created;
    }

    private static long resolveTextureViewHandle(TextureManager texMgr, Identifier location) {
        if (location == null) {
            return 0L;
        }
        AbstractTexture texture = texMgr.getTexture(location);
        if (texture == null) {
            return 0L;
        }
        GpuTextureView view = texture.getTextureView();
        if (!(view instanceof Dx12GpuTextureView dx12View)) {
            return 0L;
        }
        return dx12View.handle();
    }

    private void writeFrameUniforms(Matrix4fc viewProj, int frameFlags) {
        ByteBuffer u = this.frameUniforms;
        u.clear();
        // viewProj[16] (64B @0)
        u.putFloat(viewProj.m00()).putFloat(viewProj.m01()).putFloat(viewProj.m02()).putFloat(viewProj.m03());
        u.putFloat(viewProj.m10()).putFloat(viewProj.m11()).putFloat(viewProj.m12()).putFloat(viewProj.m13());
        u.putFloat(viewProj.m20()).putFloat(viewProj.m21()).putFloat(viewProj.m22()).putFloat(viewProj.m23());
        u.putFloat(viewProj.m30()).putFloat(viewProj.m31()).putFloat(viewProj.m32()).putFloat(viewProj.m33());
        // lightDir0[4] (16B @64)
        u.putFloat(this.l0x).putFloat(this.l0y).putFloat(this.l0z).putFloat(0.0f);
        // lightDir1[4] (16B @80)
        u.putFloat(this.l1x).putFloat(this.l1y).putFloat(this.l1z).putFloat(0.0f);
        // glintTransform[4] (16B @96)
        float gox, goy, gsx, gsy;
        if (this.glintTransformExplicit) {
            gox = this.glintOffsetX;
            goy = this.glintOffsetY;
            gsx = this.glintScaleX;
            gsy = this.glintScaleY;
        } else {
            double t = (System.nanoTime() * 1.0e-9) % 1000.0;
            gox = (float) ((t * 0.125) % 1.0);
            goy = (float) ((t * 0.0625) % 1.0);
            gsx = 1.0f;
            gsy = 1.0f;
        }
        u.putFloat(gox).putFloat(goy).putFloat(gsx).putFloat(gsy);
        // alphaCutoff (4B @112), flags (4B @116), _pad[2] (8B @120)
        u.putFloat(this.alphaCutoff).putInt(frameFlags).putInt(0).putInt(0);
        // _reserved[32] (128B @128)
        for (int i = 0; i < 32; i++) {
            u.putInt(0);
        }
        u.flip();
    }

    private static int packLightOverlay(int lightCoords, int overlayCoords) {
        int lmU = lightCoords & 0xFF;
        int lmV = (lightCoords >>> 16) & 0xFF;
        int ovU = overlayCoords & 0xFF;
        int ovV = (overlayCoords >>> 16) & 0xFF;
        return lmU | (lmV << 8) | (ovU << 16) | (ovV << 24);
    }
}
