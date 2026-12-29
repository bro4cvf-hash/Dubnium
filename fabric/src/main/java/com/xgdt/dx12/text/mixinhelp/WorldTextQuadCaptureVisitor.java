package com.xgdt.dx12.text.mixinhelp;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.gui.GpuUiTextManager;
import java.util.Arrays;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import org.joml.Matrix4fc;

/**
 * Zero-alloc visitor &amp; {@link VertexConsumer} that captures exact transformed glyph quads
 * (including bold/italic shear/drop shadow/effects) without needing package-private record
 * accessors on {@code BakedSheetGlyph}.
 *
 * <p>Shared by {@code NameTagFeatureRendererGpuMixin} and {@code TextFeatureRendererGpuMixin}.
 */
public final class WorldTextQuadCaptureVisitor implements Font.GlyphVisitor, VertexConsumer {
    private static final int MAX_QUADS = 256;

    private final long[] texHandles = new long[MAX_QUADS];
    private final float[] ox = new float[MAX_QUADS];
    private final float[] oy = new float[MAX_QUADS];
    private final float[] oz = new float[MAX_QUADS];
    private final float[] rx = new float[MAX_QUADS];
    private final float[] ry = new float[MAX_QUADS];
    private final float[] rz = new float[MAX_QUADS];
    private final float[] ux = new float[MAX_QUADS];
    private final float[] uy = new float[MAX_QUADS];
    private final float[] uz = new float[MAX_QUADS];
    private final float[] u0 = new float[MAX_QUADS];
    private final float[] v0 = new float[MAX_QUADS];
    private final float[] u1 = new float[MAX_QUADS];
    private final float[] v1 = new float[MAX_QUADS];
    private final int[] colors = new int[MAX_QUADS];
    private final int[] lights = new int[MAX_QUADS];
    private final int[] flags = new int[MAX_QUADS];
    private final boolean[] seeThroughArr = new boolean[MAX_QUADS];

    private final float[] vx = new float[4];
    private final float[] vy = new float[4];
    private final float[] vz = new float[4];
    private final float[] vu = new float[4];
    private final float[] vv = new float[4];
    private final int[] vc = new int[4];
    private final int[] vl = new int[4];

    private int vertIdx;
    private int curVert = -1;
    private int quadCount;
    private boolean aborted;

    private Matrix4fc pose;
    private int submitLight;
    private boolean submitSeeThrough;
    private long currentTexHandle;
    private int currentFlags;

    public void reset(Matrix4fc pose, int light, boolean seeThrough) {
        this.pose = pose;
        this.submitLight = light;
        this.submitSeeThrough = seeThrough;
        this.quadCount = 0;
        this.vertIdx = 0;
        this.curVert = -1;
        this.aborted = false;
    }

    public int quadCount() {
        return this.quadCount;
    }

    public boolean isAborted() {
        return this.aborted;
    }

    public void markAborted() {
        this.aborted = true;
    }

    private void captureRenderable(TextRenderable renderable, int quadFlags) {
        if (this.aborted) {
            return;
        }
        GpuTextureView tv = renderable.textureView();
        if (!(tv instanceof Dx12GpuTextureView dx12Tv)) {
            this.aborted = true;
            return;
        }
        long handle = dx12Tv.handle();
        if (handle == 0L) {
            this.aborted = true;
            return;
        }
        this.currentTexHandle = handle;
        this.currentFlags = quadFlags;
        this.vertIdx = 0;
        this.curVert = -1;
        renderable.render(this.pose, this, this.submitLight, false);
        if (this.vertIdx == 4) {
            flushQuad();
        } else if (this.vertIdx != 0) {
            this.aborted = true;
        }
    }

    private void flushQuad() {
        if (this.aborted) {
            this.vertIdx = 0;
            this.curVert = -1;
            return;
        }
        int i = this.quadCount;
        if (i >= MAX_QUADS) {
            this.aborted = true;
            this.vertIdx = 0;
            this.curVert = -1;
            return;
        }
        this.texHandles[i] = this.currentTexHandle;
        this.ox[i] = this.vx[0];
        this.oy[i] = this.vy[0];
        this.oz[i] = this.vz[0];
        this.rx[i] = this.vx[3] - this.vx[0];
        this.ry[i] = this.vy[3] - this.vy[0];
        this.rz[i] = this.vz[3] - this.vz[0];
        this.ux[i] = this.vx[1] - this.vx[0];
        this.uy[i] = this.vy[1] - this.vy[0];
        this.uz[i] = this.vz[1] - this.vz[0];
        this.u0[i] = this.vu[0];
        this.v0[i] = this.vv[0];
        this.u1[i] = this.vu[2];
        this.v1[i] = this.vv[2];
        this.colors[i] = this.vc[0];
        this.lights[i] = this.vl[0];
        this.flags[i] = this.currentFlags;
        this.seeThroughArr[i] = this.submitSeeThrough;
        this.quadCount = i + 1;
        this.vertIdx = 0;
        this.curVert = -1;
    }

    public boolean flushToManager(GpuUiTextManager mgr) {
        boolean allOk = true;
        for (int i = 0, n = this.quadCount; i < n; i++) {
            if (!mgr.captureGlyph(
                    this.texHandles[i],
                    this.seeThroughArr[i],
                    this.ox[i], this.oy[i], this.oz[i],
                    this.lights[i],
                    this.rx[i], this.ry[i], this.rz[i],
                    this.flags[i],
                    this.ux[i], this.uy[i], this.uz[i],
                    this.colors[i],
                    this.u0[i], this.v0[i], this.u1[i], this.v1[i])) {
                allOk = false;
            }
        }
        return allOk;
    }

    public boolean flushTransformedToManager(Matrix4fc pose, int light, boolean seeThrough, GpuUiTextManager mgr) {
        float m00 = pose.m00(), m01 = pose.m01(), m02 = pose.m02();
        float m10 = pose.m10(), m11 = pose.m11(), m12 = pose.m12();
        float m20 = pose.m20(), m21 = pose.m21(), m22 = pose.m22();
        float m30 = pose.m30(), m31 = pose.m31(), m32 = pose.m32();
        int glyphFlags = seeThrough ? 1 : 0;
        boolean allOk = true;
        for (int i = 0, n = this.quadCount; i < n; i++) {
            float lx = this.ox[i], ly = this.oy[i], lz = this.oz[i];
            float lrx = this.rx[i], lry = this.ry[i], lrz = this.rz[i];
            float lux = this.ux[i], luy = this.uy[i], luz = this.uz[i];
            int qFlags = (this.flags[i] == 2) ? 2 : glyphFlags;
            if (!mgr.captureGlyph(
                    this.texHandles[i],
                    seeThrough,
                    m00 * lx + m10 * ly + m20 * lz + m30,
                    m01 * lx + m11 * ly + m21 * lz + m31,
                    m02 * lx + m12 * ly + m22 * lz + m32,
                    light,
                    m00 * lrx + m10 * lry + m20 * lrz,
                    m01 * lrx + m11 * lry + m21 * lrz,
                    m02 * lrx + m12 * lry + m22 * lrz,
                    qFlags,
                    m00 * lux + m10 * luy + m20 * luz,
                    m01 * lux + m11 * luy + m21 * luz,
                    m02 * lux + m12 * luy + m22 * luz,
                    this.colors[i],
                    this.u0[i], this.v0[i], this.u1[i], this.v1[i])) {
                allOk = false;
            }
        }
        return allOk;
    }

    public NameTagQuadCache.CachedTagQuads snapshotLocal() {
        int n = this.quadCount;
        boolean[] isEffect = new boolean[n];
        for (int i = 0; i < n; i++) {
            isEffect[i] = (this.flags[i] == 2);
        }
        return new NameTagQuadCache.CachedTagQuads(
                n,
                Arrays.copyOf(this.texHandles, n),
                Arrays.copyOf(this.ox, n),
                Arrays.copyOf(this.oy, n),
                Arrays.copyOf(this.oz, n),
                Arrays.copyOf(this.rx, n),
                Arrays.copyOf(this.ry, n),
                Arrays.copyOf(this.rz, n),
                Arrays.copyOf(this.ux, n),
                Arrays.copyOf(this.uy, n),
                Arrays.copyOf(this.uz, n),
                Arrays.copyOf(this.u0, n),
                Arrays.copyOf(this.v0, n),
                Arrays.copyOf(this.u1, n),
                Arrays.copyOf(this.v1, n),
                Arrays.copyOf(this.colors, n),
                isEffect);
    }

    @Override
    public void acceptGlyph(TextRenderable.Styled glyph) {
        captureRenderable(glyph, this.submitSeeThrough ? 1 : 0);
    }

    @Override
    public void acceptEffect(TextRenderable effect) {
        captureRenderable(effect, 2);
    }

    @Override
    public void acceptRenderable(TextRenderable renderable) {
        captureRenderable(renderable, this.submitSeeThrough ? 1 : 0);
    }

    @Override
    public VertexConsumer addVertex(float x, float y, float z) {
        if (this.aborted) {
            return this;
        }
        if (this.vertIdx == 4) {
            flushQuad();
            if (this.aborted) {
                return this;
            }
        }
        int k = this.vertIdx;
        this.vx[k] = x;
        this.vy[k] = y;
        this.vz[k] = z;
        this.vc[k] = 0xFFFFFFFF;
        this.vl[k] = this.submitLight;
        this.curVert = k;
        this.vertIdx = k + 1;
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
        int k = this.curVert;
        if (k >= 0 && k < 4) {
            this.vl[k] = (u & 0xFFFF) | ((v & 0xFFFF) << 16);
        }
        return this;
    }

    @Override
    public VertexConsumer setUv3(float u, float v) {
        return this;
    }

    @Override
    public VertexConsumer setLight(int light) {
        int k = this.curVert;
        if (k >= 0 && k < 4) {
            this.vl[k] = light;
        }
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
