package com.xgdt.dx12.gui;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Matrix4fc;

/**
 * Direct staging buffers and uniform packing helpers for {@link GpuUiTextManager}.
 */
final class GpuUiTextBuffers {
    static final class GlyphBucket {
        long fontTexViewHandle;
        boolean seeThrough;
        final ByteBuffer staging;
        final int capacity;
        int count;

        GlyphBucket(long fontTexViewHandle, boolean seeThrough, int maxGlyphs) {
            this.fontTexViewHandle = fontTexViewHandle;
            this.seeThrough = seeThrough;
            this.capacity = maxGlyphs;
            this.staging = ByteBuffer.allocateDirect(maxGlyphs * GpuUiTextManager.GLYPH_INSTANCE_BYTES)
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

    private final GlyphBucket[] glyphBuckets = new GlyphBucket[GpuUiTextManager.MAX_GLYPH_BUCKETS];
    private int glyphBucketCount = 0;
    private int activeGlyphBuckets = 0;

    private ByteBuffer uiQuadStaging;
    private int uiQuadCapacity = 0;
    private int uiQuadCount = 0;

    final ByteBuffer frameUniforms =
        ByteBuffer.allocateDirect(GpuUiTextManager.FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    boolean appendGlyph(
            long fontTexViewHandle,
            boolean seeThrough,
            float ox, float oy, float oz,
            int light,
            float rx, float ry, float rz,
            int flags,
            float ux, float uy, float uz,
            int color,
            float u0, float v0, float u1, float v1) {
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

    boolean appendUiQuad(
            float x0, float y0, float x1, float y1,
            float u0, float v0, float u1, float v1,
            float scMinX, float scMinY, float scMaxX, float scMaxY,
            int color, int texSlot, int flags, int colorBottom) {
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

    void writeFrameUniforms(Matrix4fc viewProj, int screenW, int screenH, int frameFlags) {
        float w = Math.max(1, screenW);
        float h = Math.max(1, screenH);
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
    }

    int flushWorldText(long cmdCtx, long lightmapHandle, boolean hasDepth, boolean flipY, int width, int height) {
        int gpuFlushed = 0, fallbackFlushed = 0;
        long bytesUploaded = 0L;
        for (int i = 0; i < this.activeGlyphBuckets; i++) {
            GlyphBucket bucket = this.glyphBuckets[i];
            int count = bucket.count;
            if (count <= 0) continue;
            boolean ok = com.xgdt.dx12.dx12.Dx12GpuUiTextNative.renderGlyphs(
                cmdCtx, bucket.staging, 0, count, bucket.fontTexViewHandle,
                lightmapHandle, bucket.seeThrough, hasDepth, flipY, width, height);
            if (ok) {
                gpuFlushed += count;
                bytesUploaded += (long) count * GpuUiTextManager.GLYPH_INSTANCE_BYTES;
            } else {
                fallbackFlushed += count;
            }
            bucket.clear();
        }
        this.activeGlyphBuckets = 0;
        com.xgdt.dx12.dx12.Dx12RenderProf.recordWave(
            com.xgdt.dx12.dx12.Dx12RenderProf.WAVE_WORLD_TEXT, gpuFlushed, fallbackFlushed, bytesUploaded);
        return gpuFlushed;
    }

    int getActiveGlyphBuckets() {
        return this.activeGlyphBuckets;
    }

    GlyphBucket getGlyphBucket(int index) {
        return this.glyphBuckets[index];
    }

    void resetActiveGlyphBuckets() {
        this.activeGlyphBuckets = 0;
    }

    ByteBuffer getUiQuadStaging() {
        return this.uiQuadStaging;
    }

    int getGlyphCount() {
        int total = 0;
        for (int i = 0; i < this.activeGlyphBuckets; i++) {
            total += this.glyphBuckets[i].count;
        }
        return total;
    }

    int getUiQuadCount() {
        return this.uiQuadCount;
    }

    void clearGlyphBuckets() {
        for (int i = 0; i < this.activeGlyphBuckets; i++) {
            this.glyphBuckets[i].clear();
        }
        this.activeGlyphBuckets = 0;
    }

    void clearUiQuads() {
        this.uiQuadCount = 0;
        if (this.uiQuadStaging != null) {
            this.uiQuadStaging.clear();
        }
    }

    private GlyphBucket getOrCreateGlyphBucket(long fontTexViewHandle, boolean seeThrough) {
        for (int i = 0; i < this.activeGlyphBuckets; i++) {
            GlyphBucket bucket = this.glyphBuckets[i];
            if (bucket.fontTexViewHandle == fontTexViewHandle && bucket.seeThrough == seeThrough) {
                return bucket;
            }
        }
        if (this.activeGlyphBuckets >= GpuUiTextManager.MAX_GLYPH_BUCKETS) {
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
            this.uiQuadStaging = ByteBuffer.allocateDirect(this.uiQuadCapacity * GpuUiTextManager.UI_QUAD_INSTANCE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        }
        return this.uiQuadStaging;
    }
}
