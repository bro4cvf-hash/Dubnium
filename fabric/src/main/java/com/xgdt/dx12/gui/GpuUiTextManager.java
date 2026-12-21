package com.xgdt.dx12.gui;

import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuUiTextNative;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import java.nio.ByteBuffer;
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

    private final GpuUiTextBuffers buffers = new GpuUiTextBuffers();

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
        this.buffers.clearGlyphBuckets();
        this.buffers.clearUiQuads();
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
        return this.buffers.appendGlyph(fontTexViewHandle, seeThrough, ox, oy, oz, light,
            rx, ry, rz, flags, ux, uy, uz, color, u0, v0, u1, v1);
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
        return this.buffers.appendUiQuad(x0, y0, x1, y1, u0, v0, u1, v1,
            scMinX, scMinY, scMaxX, scMaxY, color, texSlot, flags, colorBottom);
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
        int frameFlags = FRAME_FLAG_REVERSE_Z | (flipY ? FRAME_FLAG_FLIP_Y : 0);
        this.buffers.writeFrameUniforms(viewProj, screenW, screenH, frameFlags);
        return Dx12GpuUiTextNative.setFrameUniforms(cmdCtx, this.buffers.frameUniforms, 0);
    }

    /**
     * Flushes all non-empty 3D world text glyph buckets via {@link Dx12GpuUiTextNative#renderGlyphs},
     * records {@link Dx12RenderProf#WAVE_WORLD_TEXT}, and clears the glyph buckets.
     */
    public void flushWorldText(long cmdCtx, long lightmapHandle, boolean hasDepth, boolean flipY,
                               int width, int height) {
        int total = getGlyphCount();
        if (total <= 0) {
            this.buffers.clearGlyphBuckets();
            return;
        }
        if (!this.initialized || cmdCtx == 0L || !Dx12GpuUiTextNative.isAvailable()) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_WORLD_TEXT, 0, total, 0L);
            this.buffers.clearGlyphBuckets();
            return;
        }
        this.buffers.flushWorldText(cmdCtx, lightmapHandle, hasDepth, flipY, width, height);
    }

    /**
     * Flushes a contiguous slice {@code [startIdx, startIdx + count)} of captured 2D HUD quads
     * without clearing the staging buffer (allowing ordered interleaving with vanilla draws).
     */
    public boolean flushUiQuadRange(long cmdCtx, int startIdx, int count, int width, int height, boolean hasDepth) {
        if (count <= 0) {
            return true;
        }
        ByteBuffer staging = this.buffers.getUiQuadStaging();
        if (startIdx < 0 || startIdx + count > this.buffers.getUiQuadCount()
                || !this.initialized || cmdCtx == 0L || staging == null
                || !Dx12GpuUiTextNative.isAvailable()) {
            Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_HUD, 0, count, 0L);
            return false;
        }

        int srcOffset = startIdx * UI_QUAD_INSTANCE_BYTES;
        boolean ok = Dx12GpuUiTextNative.renderUiQuads(cmdCtx, staging, srcOffset, count, width, height, hasDepth);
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
        int count = this.buffers.getUiQuadCount();
        if (count <= 0) {
            this.buffers.clearUiQuads();
            this.inFrame = false;
            this.frameConfigValid = false;
            return;
        }
        flushUiQuadRange(cmdCtx, 0, count, width, height, hasDepth);
        this.buffers.clearUiQuads();
        this.inFrame = false;
        this.frameConfigValid = false;
    }

    public void clearUiQuadsOnly() {
        this.buffers.clearUiQuads();
        refreshFrameConfig();
    }

    public int getGlyphCount() {
        return this.buffers.getGlyphCount();
    }

    public int getUiQuadCount() {
        return this.buffers.getUiQuadCount();
    }

    public void clearAll() {
        this.buffers.clearGlyphBuckets();
        this.buffers.clearUiQuads();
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
}
