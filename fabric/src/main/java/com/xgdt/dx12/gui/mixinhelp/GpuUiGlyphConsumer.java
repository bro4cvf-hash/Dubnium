package com.xgdt.dx12.gui.mixinhelp;

import com.mojang.blaze3d.vertex.VertexConsumer;

/**
 * Reusable zero-allocation {@link VertexConsumer} for capturing axis-aligned
 * rectangular glyphs from {@link net.minecraft.client.gui.font.TextRenderable}.
 */
public final class GpuUiGlyphConsumer implements VertexConsumer {
    public final float[] vx = new float[4];
    public final float[] vy = new float[4];
    public final float[] vu = new float[4];
    public final float[] vv = new float[4];
    public final int[] vc = new int[4];
    private int vertIdx;
    private int curVert;
    private boolean overflow;

    public void reset() {
        this.vertIdx = 0;
        this.curVert = -1;
        this.overflow = false;
    }

    public boolean isAxisAlignedQuad() {
        if (this.overflow || this.vertIdx != 4) {
            return false;
        }
        // Reject sheared (italic) or rotated glyphs, and non-uniform vertex colors
        return this.vx[0] == this.vx[1]
                && this.vx[2] == this.vx[3]
                && this.vy[0] == this.vy[3]
                && this.vy[1] == this.vy[2]
                && this.vc[0] == this.vc[1]
                && this.vc[0] == this.vc[2]
                && this.vc[0] == this.vc[3];
    }

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        if (this.vertIdx >= 4) {
            this.overflow = true;
            return this;
        }
        int k = this.vertIdx++;
        this.vx[k] = x;
        this.vy[k] = y;
        this.vu[k] = 0.0f;
        this.vv[k] = 0.0f;
        this.vc[k] = 0xFFFFFFFF;
        this.curVert = k;
        return this;
    }

    @Override
    public VertexConsumer setColor(int r, int g, int b, int a) {
        int k = this.curVert;
        if (k >= 0 && k < 4) {
            this.vc[k] = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
        }
        return this;
    }

    @Override
    public VertexConsumer setColor(int color) {
        int k = this.curVert;
        if (k >= 0 && k < 4) {
            this.vc[k] = color;
        }
        return this;
    }

    @Override
    public VertexConsumer setUv(float u, float v) {
        int k = this.curVert;
        if (k >= 0 && k < 4) {
            this.vu[k] = u;
            this.vv[k] = v;
        }
        return this;
    }

    @Override
    public VertexConsumer setUv1(int u, int v) {
        return this;
    }

    @Override
    public VertexConsumer setUv2(int u, int v) {
        return this;
    }

    @Override
    public VertexConsumer setUv3(float u, float v) {
        return this;
    }

    @Override
    public VertexConsumer setLight(int light) {
        return this;
    }

    @Override
    public VertexConsumer setNormal(float x, float y, float z) {
        return this;
    }

    @Override
    public VertexConsumer setLineWidth(float width) {
        return this;
    }
}
