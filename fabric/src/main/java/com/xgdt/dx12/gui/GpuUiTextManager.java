package com.xgdt.dx12.gui;

import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuUiTextNative;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Per-frame zero-allocation staging collector and dispatcher for GPU-driven
 * 3D world text glyphs and 2D HUD quads.
 *
 * <p>Binary layouts (little-endian):
 * <ul>
 *   <li>{@code GpuGlyphInstance} (64B): {@code float ox,oy,oz (12B), int light (4B); float rx,ry,rz (12B), int flags (4B); float ux,uy,uz (12B), int color (4B); float u0,v0,u1,v1 (16B);}</li>
 *   <li>{@code GpuUiQuadInstance} (64B): {@code float x0,y0,x1,y1 (16B); float u0,v0,u1,v1 (16B); int scMinX,scMinY,scMaxX,scMaxY (16B); int color,texSlot,flags,colorBottom (16B);}</li>
 *   <li>{@code GpuUiTextFrameUniforms} (256B): {@code float viewProj[16] (64B @0); float screenW,screenH,invScreenW,invScreenH (16B @64); int flags (4B @80: bit0=FlipY, bit1=ReverseZ); int _pad[3] (12B @84); int _reserved[40] (160B @96);}</li>
 * </ul>
 */
public final class GpuUiTextManager {
    public static final int GLYPH_INSTANCE_BYTES = 64;
    public static final int UI_QUAD_INSTANCE_BYTES = 64;
    public static final int FRAME_UNIFORMS_BYTES = 256;
    public static final int MAX_GLYPH_BUCKETS = 8;

    // Frame uniform flags (matches native GpuUiTextFrameUniforms)
    public static final int FRAME_FLAG_FLIP_Y = 1;
    public static final int FRAME_FLAG_REVERSE_Z = 1 << 1;

    // UI quad flags (matches native GpuUiQuadInstance)
    public static final int UI_FLAG_SOLID_NO_TEX = 1;
    public static final int UI_FLAG_ALPHA_CUTOUT = 1 << 1;
    public static final int UI_FLAG_VERTICAL_GRADIENT = 1 << 2;
    public static final int UI_FLAG_LINEAR_SAMPLE = 1 << 3;

    private static final Matrix4f IDENTITY_4F = new Matrix4f();

    private static final GpuUiTextManager INSTANCE = new GpuUiTextManager();

    public static GpuUiTextManager getInstance() {
        return INSTANCE;
    }

    private static final class GlyphBucket {
        long fontTexViewHandle;
        boolean seeThrough;
        final ByteBuffer staging;
        final int capacity;
        int count;

        GlyphBucket(long fontTexViewHandle, boolean seeThrough, int maxGlyphs) {
            this.fontTexViewHandle = fontTexViewHandle;
            this.seeThrough = seeThrough;
            this.capacity = maxGlyphs;
            this.staging = ByteBuffer.allocateDirect(maxGlyphs * GLYPH_INSTANCE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        }

        void resetKey(long fontTexViewHandle, boolean seeThrough) {
            this.fontTexViewHandle = fontTexViewHandle;
            this.seeThrough = seeThrough;
            clear();
        }

        void clear() {
            this.count = 0;
            this.staging.clear();
        }
    }

    private final GlyphBucket[] glyphBuckets = new GlyphBucket[MAX_GLYPH_BUCKETS];
    private int glyphBucketCount = 0;
    private int activeGlyphBuckets = 0;

    private ByteBuffer uiQuadStaging;
    private int uiQuadCapacity = 0;
    private int uiQuadCount = 0;

    private final ByteBuffer frameUniforms =
        ByteBuffer.allocateDirect(FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    private boolean initAttempted = false;
    private boolean initialized = false;
    private boolean inFrame = false;
    private boolean frameConfigValid = false;
    private boolean cachedWorldTextEnabled = false;
    private boolean cachedHudEnabled = false;

    private GpuUiTextManager() {}

    private void refreshFrameConfig() {
        this.cachedWorldTextEnabled = GpuUiTextConfig.shouldUseGpuWorldText();
        this.cachedHudEnabled = GpuUiTextConfig.shouldUseGpuHud();
        this.frameConfigValid = true;
    }

    public boolean ensureInitialized() {
        if (this.initialized) {
            return Dx12GpuUiTextNative.isAvailable();
        }
        if (this.initAttempted) {
            return false;
        }
        if (!GpuUiTextConfig.shouldUseAny()
                || !Dx12GpuUiTextNative.isLibraryLoaded()
                || Dx12Device.sharedEncoder() == null) {
            return false;
        }
        this.initAttempted = true;
        try {
            boolean ok = Dx12GpuUiTextNative.init(GpuUiTextConfig.MAX_GLYPHS, GpuUiTextConfig.MAX_UI_QUADS);
            this.initialized = ok;
            return ok;
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    public boolean isInFrame() {
        return this.inFrame;
    }

    public void beginFrame() {
        clearGlyphBuckets();
        clearUiQuads();
        refreshFrameConfig();
        this.inFrame = true;
        if (this.initialized && Dx12GpuUiTextNative.isAvailable()) {
            Dx12GpuUiTextNative.beginFrame();
        }
    }

    /**
     * Ensures native per-frame descriptor/CBV/instance cursors are reset even on
     * UI-only screens (e.g. TitleScreen) where {@code TextFeatureRenderer} never runs.
     * Safe to call after HUD quads have already been staged (does not clear staging).
     */
    public void ensureNativeFrameStarted() {
        if (!this.inFrame) {
            refreshFrameConfig();
            this.inFrame = true;
            if (this.initialized && Dx12GpuUiTextNative.isAvailable()) {
                Dx12GpuUiTextNative.beginFrame();
            }
        } else if (!this.frameConfigValid) {
            refreshFrameConfig();
        }
    }

    /**
     * Marks the end of the combined world-text + HUD frame after {@code GuiRenderer.draw()}
     * finishes so the next frame cleanly rotates native ring slots.
     */
    public void endHudFrame() {
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    /**
     * Captures a single 3D world text glyph into the bucket matching {@code (fontTexViewHandle, seeThrough)}.
     *
     * @return {@code true} if captured, {@code false} if disabled, uninitialized, or bucket full.
     */
    public boolean captureGlyph(
            long fontTexViewHandle,
            boolean seeThrough,
            float ox, float oy, float oz,
            int light,
            float rx, float ry, float rz,
            int flags,
            float ux, float uy, float uz,
            int color,
            float u0, float v0, float u1, float v1) {
        boolean allowed = this.frameConfigValid
            ? this.cachedWorldTextEnabled
            : GpuUiTextConfig.shouldUseGpuWorldText();
        if (fontTexViewHandle == 0L || !allowed || (!this.initialized && !ensureInitialized())) {
            return false;
        }
        GlyphBucket bucket = getOrCreateGlyphBucket(fontTexViewHandle, seeThrough);
        if (bucket == null || bucket.count >= bucket.capacity) {
            return false;
        }

        ByteBuffer buf = bucket.staging;
        buf.putFloat(ox).putFloat(oy).putFloat(oz).putInt(light);
        buf.putFloat(rx).putFloat(ry).putFloat(rz).putInt(flags);
        buf.putFloat(ux).putFloat(uy).putFloat(uz).putInt(color);
        buf.putFloat(u0).putFloat(v0).putFloat(u1).putFloat(v1);
        bucket.count++;
        return true;
    }

    /**
     * Registers a {@code Dx12GpuTextureView} handle in the native bindless UI texture table.
     *
     * @return bindless slot {@code [0..255]}, or {@code -1} on failure or table full.
     */
    public int registerUiTex(long texViewHandle) {
        if (texViewHandle == 0L || !this.initialized || !Dx12GpuUiTextNative.isAvailable()) {
            return -1;
        }
        try {
            return Dx12GpuUiTextNative.registerUiTex(texViewHandle);
        } catch (UnsatisfiedLinkError | RuntimeException ignored) {
            return -1;
        }
    }

    /**
     * Captures a single 2D HUD quad into the single staging buffer.
     *
     * @return {@code true} if captured, {@code false} if disabled, uninitialized, or buffer full.
     */
    public boolean captureUiQuad(
            float x0, float y0, float x1, float y1,
            float u0, float v0, float u1, float v1,
            float scMinX, float scMinY, float scMaxX, float scMaxY,
            int color, int texSlot, int flags) {
        return captureUiQuad(x0, y0, x1, y1, u0, v0, u1, v1,
                scMinX, scMinY, scMaxX, scMaxY, color, texSlot, flags, color);
    }

    /**
     * Captures a single 2D HUD quad with an explicit bottom vertex color (used when
     * {@link #UI_FLAG_VERTICAL_GRADIENT} is set).
     *
     * @return {@code true} if captured, {@code false} if disabled, uninitialized, or buffer full.
     */
    public boolean captureUiQuad(
            float x0, float y0, float x1, float y1,
            float u0, float v0, float u1, float v1,
            float scMinX, float scMinY, float scMaxX, float scMaxY,
            int color, int texSlot, int flags, int colorBottom) {
        boolean allowed = this.frameConfigValid
            ? this.cachedHudEnabled
            : GpuUiTextConfig.shouldUseGpuHud();
        if (!allowed || (!this.initialized && !ensureInitialized())) {
            return false;
        }
        ByteBuffer buf = ensureUiQuadBuffer();
        if (this.uiQuadCount >= this.uiQuadCapacity) {
            return false;
        }

        buf.putFloat(x0).putFloat(y0).putFloat(x1).putFloat(y1);
        buf.putFloat(u0).putFloat(v0).putFloat(u1).putFloat(v1);
        buf.putInt((int) scMinX).putInt((int) scMinY).putInt((int) scMaxX).putInt((int) scMaxY);
        buf.putInt(color).putInt(texSlot).putInt(flags).putInt(colorBottom);
        this.uiQuadCount++;
        return true;
    }

    /**
     * Uploads {@code GpuUiTextFrameUniforms} configured for top-left pixel-space 2D HUD quads
     * (identity {@code viewProj}, {@code flipY = false}, {@code FRAME_FLAG_REVERSE_Z}).
     */
    public boolean prepareHud(long cmdCtx, int screenW, int screenH) {
        return prepareDraw(cmdCtx, IDENTITY_4F, screenW, screenH, false);
    }

    /**
     * Writes and uploads {@code GpuUiTextFrameUniforms} (256B) for the current frame.
     */
    public boolean prepareDraw(long cmdCtx, Matrix4fc viewProj, int screenW, int screenH, boolean flipY) {
        if (!this.initialized || cmdCtx == 0L || viewProj == null || !Dx12GpuUiTextNative.isAvailable()) {
            return false;
        }
        float w = Math.max(1, screenW);
        float h = Math.max(1, screenH);
        int frameFlags = FRAME_FLAG_REVERSE_Z | (flipY ? FRAME_FLAG_FLIP_Y : 0);

        ByteBuffer u = this.frameUniforms;
        u.clear();
        // viewProj[16] (64B @0)
        u.putFloat(viewProj.m00()).putFloat(viewProj.m01()).putFloat(viewProj.m02()).putFloat(viewProj.m03());
        u.putFloat(viewProj.m10()).putFloat(viewProj.m11()).putFloat(viewProj.m12()).putFloat(viewProj.m13());
        u.putFloat(viewProj.m20()).putFloat(viewProj.m21()).putFloat(viewProj.m22()).putFloat(viewProj.m23());
        u.putFloat(viewProj.m30()).putFloat(viewProj.m31()).putFloat(viewProj.m32()).putFloat(viewProj.m33());
        // screenW, screenH, invScreenW, invScreenH (16B @64)
        u.putFloat(w).putFloat(h).putFloat(1.0f / w).putFloat(1.0f / h);
        // flags (4B @80)
        u.putInt(frameFlags);
        // _pad[3] (12B @84) + _reserved[40] (160B @96)
        for (int i = 0; i < 43; i++) {
            u.putInt(0);
        }
        u.flip();

        return Dx12GpuUiTextNative.setFrameUniforms(cmdCtx, u, 0);
    }

    /**
     * Flushes all non-empty 3D world text glyph buckets via {@link Dx12GpuUiTextNative#renderGlyphs},
     * records {@link Dx12RenderProf#WAVE_WORLD_TEXT}, and clears the glyph buckets.
     */
    public void flushWorldText(long cmdCtx, long lightmapHandle, boolean hasDepth, boolean flipY,
                               int width, int height) {
        int total = getGlyphCount();
        if (total <= 0) {
            clearGlyphBuckets();
            return;
        }
        if (!this.initialized || cmdCtx == 0L || !Dx12GpuUiTextNative.isAvailable()) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_WORLD_TEXT, 0, total, 0L);
            clearGlyphBuckets();
            return;
        }

        int gpuFlushed = 0;
        int fallbackFlushed = 0;
        long bytesUploaded = 0L;

        for (int i = 0; i < this.activeGlyphBuckets; i++) {
            GlyphBucket bucket = this.glyphBuckets[i];
            int count = bucket.count;
            if (count <= 0) {
                continue;
            }
            boolean ok = Dx12GpuUiTextNative.renderGlyphs(
                cmdCtx,
                bucket.staging,
                0,
                count,
                bucket.fontTexViewHandle,
                lightmapHandle,
                bucket.seeThrough,
                hasDepth,
                flipY,
                width,
                height
            );
            if (ok) {
                gpuFlushed += count;
                bytesUploaded += (long) count * GLYPH_INSTANCE_BYTES;
            } else {
                fallbackFlushed += count;
            }
            bucket.clear();
        }
        this.activeGlyphBuckets = 0;

        Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_WORLD_TEXT, gpuFlushed, fallbackFlushed, bytesUploaded);
    }

    /**
     * Flushes a contiguous slice {@code [startIdx, startIdx + count)} of captured 2D HUD quads
     * without clearing the staging buffer (allowing ordered interleaving with vanilla draws).
     */
    public boolean flushUiQuadRange(long cmdCtx, int startIdx, int count, int width, int height, boolean hasDepth) {
        if (count <= 0) {
            return true;
        }
        if (startIdx < 0 || startIdx + count > this.uiQuadCount
                || !this.initialized || cmdCtx == 0L || this.uiQuadStaging == null
                || !Dx12GpuUiTextNative.isAvailable()) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_HUD, 0, count, 0L);
            return false;
        }

        int srcOffset = startIdx * UI_QUAD_INSTANCE_BYTES;
        boolean ok = Dx12GpuUiTextNative.renderUiQuads(cmdCtx, this.uiQuadStaging, srcOffset, count, width, height, hasDepth);
        if (ok) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_HUD, count, 0, (long) count * UI_QUAD_INSTANCE_BYTES);
        } else {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_HUD, 0, count, 0L);
        }
        return ok;
    }

    /**
     * Flushes all captured 2D HUD quads via {@link Dx12GpuUiTextNative#renderUiQuads},
     * records {@link Dx12RenderProf#WAVE_HUD}, and clears the quad staging buffer.
     */
    public void flushUiQuads(long cmdCtx, int width, int height) {
        flushUiQuads(cmdCtx, width, height, false);
    }

    /**
     * Flushes all captured 2D HUD quads via {@link Dx12GpuUiTextNative#renderUiQuads},
     * records {@link Dx12RenderProf#WAVE_HUD}, and clears the quad staging buffer.
     */
    public void flushUiQuads(long cmdCtx, int width, int height, boolean hasDepth) {
        int count = this.uiQuadCount;
        if (count <= 0) {
            clearUiQuads();
            this.inFrame = false;
            this.frameConfigValid = false;
            return;
        }
        flushUiQuadRange(cmdCtx, 0, count, width, height, hasDepth);
        clearUiQuads();
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    public void clearUiQuadsOnly() {
        clearUiQuads();
        refreshFrameConfig();
    }

    public int getGlyphCount() {
        int total = 0;
        for (int i = 0; i < this.activeGlyphBuckets; i++) {
            total += this.glyphBuckets[i].count;
        }
        return total;
    }

    public int getUiQuadCount() {
        return this.uiQuadCount;
    }

    public void clearAll() {
        clearGlyphBuckets();
        clearUiQuads();
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    public void shutdown() {
        clearAll();
        if (this.initialized && Dx12GpuUiTextNative.isLibraryLoaded()) {
            try {
                Dx12GpuUiTextNative.shutdown();
            } catch (UnsatisfiedLinkError ignored) {}
        }
        this.initialized = false;
        this.initAttempted = false;
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    public static void shutdownIfInitialized() {
        if (INSTANCE.initialized) {
            INSTANCE.shutdown();
        }
    }

    private GlyphBucket getOrCreateGlyphBucket(long fontTexViewHandle, boolean seeThrough) {
        for (int i = 0; i < this.activeGlyphBuckets; i++) {
            GlyphBucket bucket = this.glyphBuckets[i];
            if (bucket.fontTexViewHandle == fontTexViewHandle && bucket.seeThrough == seeThrough) {
                return bucket;
            }
        }
        if (this.activeGlyphBuckets >= MAX_GLYPH_BUCKETS) {
            return null;
        }
        int idx = this.activeGlyphBuckets++;
        GlyphBucket bucket = this.glyphBuckets[idx];
        if (bucket == null) {
            bucket = new GlyphBucket(fontTexViewHandle, seeThrough, GpuUiTextConfig.MAX_GLYPHS);
            this.glyphBuckets[idx] = bucket;
            this.glyphBucketCount++;
        } else {
            bucket.resetKey(fontTexViewHandle, seeThrough);
        }
        return bucket;
    }

    private ByteBuffer ensureUiQuadBuffer() {
        if (this.uiQuadStaging == null) {
            this.uiQuadCapacity = GpuUiTextConfig.MAX_UI_QUADS;
            this.uiQuadStaging = ByteBuffer.allocateDirect(this.uiQuadCapacity * UI_QUAD_INSTANCE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        }
        return this.uiQuadStaging;
    }

    private void clearGlyphBuckets() {
        for (int i = 0; i < this.activeGlyphBuckets; i++) {
            this.glyphBuckets[i].clear();
        }
        this.activeGlyphBuckets = 0;
    }

    private void clearUiQuads() {
        this.uiQuadCount = 0;
        if (this.uiQuadStaging != null) {
            this.uiQuadStaging.clear();
        }
    }
}
