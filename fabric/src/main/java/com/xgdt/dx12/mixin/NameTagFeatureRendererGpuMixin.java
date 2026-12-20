package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.gui.GpuUiTextConfig;
import com.xgdt.dx12.gui.GpuUiTextManager;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.NameTagFeatureRenderer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 6: Conservative, zero-alloc GPU instancing capture for 3D entity name tags
 * ({@link NameTagFeatureRenderer}), covering both background quads ({@code flags = 2})
 * and glyph quads including {@link Font.DisplayMode#SEE_THROUGH}.
 *
 * <p>Flushed together with {@link TextFeatureRendererGpuMixin.PreparedFrameMixin}
 * at {@code FeatureRenderDispatcher$PreparedFrame#executeTranslucent()} RETURN.
 */
@Mixin(NameTagFeatureRenderer.class)
public abstract class NameTagFeatureRendererGpuMixin
        extends RenderTypeFeatureRenderer<NameTagFeatureRenderer.Submit> {

    @Unique
    private static final int DX12_TAG_CACHE_SETS = 256;

    @Unique
    private static final int DX12_TAG_CACHE_SET_MASK = DX12_TAG_CACHE_SETS - 1;

    @Unique
    private static final int DX12_TAG_CACHE_SLOTS = DX12_TAG_CACHE_SETS * 2;

    @Unique
    private static final int DX12_TAG_CACHE_TTL = 256;

    @Unique
    private static final Matrix4f DX12_IDENTITY_POSE = new Matrix4f();

    @Unique
    private final QuadCaptureVisitor dx12_captureVisitor = new QuadCaptureVisitor();

    @Unique
    private final FallbackVisitor dx12_fallbackVisitor = new FallbackVisitor();

    @Unique
    private final ObfuscationCheckSink dx12_obfuscationCheck = new ObfuscationCheckSink();

    // 2-way set-associative local-space quad cache shared across NORMAL and SEE_THROUGH passes.
    // Pose, light, and seeThrough are always applied from the current Submit on every hit.
    @Unique
    private Font dx12_cacheFont;

    @Unique
    private int dx12_cacheTick;

    @Unique
    private final Component[] dx12_tagText = new Component[DX12_TAG_CACHE_SLOTS];

    @Unique
    private final int[] dx12_tagXBits = new int[DX12_TAG_CACHE_SLOTS];

    @Unique
    private final int[] dx12_tagYBits = new int[DX12_TAG_CACHE_SLOTS];

    @Unique
    private final int[] dx12_tagColor = new int[DX12_TAG_CACHE_SLOTS];

    @Unique
    private final int[] dx12_tagBgColor = new int[DX12_TAG_CACHE_SLOTS];

    @Unique
    private final int[] dx12_tagHash = new int[DX12_TAG_CACHE_SLOTS];

    @Unique
    private final int[] dx12_tagRefreshTick = new int[DX12_TAG_CACHE_SLOTS];

    @Unique
    private final CachedTagQuads[] dx12_tagQuads = new CachedTagQuads[DX12_TAG_CACHE_SLOTS];

    @Unique
    private final byte[] dx12_tagLru = new byte[DX12_TAG_CACHE_SETS];

    @Unique
    private static boolean dx12_captureErrorLogged;

    @Unique
    private static boolean dx12_fullWarnLogged;

    @Inject(method = "buildGroup", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_captureNameTags(
            FeatureFrameContext context,
            List<NameTagFeatureRenderer.Submit> submits,
            CallbackInfo ci) {
        if (!GpuUiTextConfig.shouldUseGpuWorldText() || submits == null || submits.isEmpty()) {
            return;
        }
        GpuUiTextManager mgr;
        try {
            mgr = GpuUiTextManager.getInstance();
            if (Dx12Device.sharedEncoder() == null || !mgr.ensureInitialized() || !mgr.isInFrame()) {
                return;
            }
        } catch (Throwable t) {
            if (!dx12_captureErrorLogged) {
                dx12_captureErrorLogged = true;
                System.err.println("[dx12-gpu-text] NameTagFeatureRenderer init error: " + t);
            }
            return;
        }

        Font font = context.font();
        if (font != this.dx12_cacheFont) {
            dx12_clearTagCache();
            this.dx12_cacheFont = font;
        }
        int tick = ++this.dx12_cacheTick;

        QuadCaptureVisitor capture = this.dx12_captureVisitor;
        FallbackVisitor fallback = this.dx12_fallbackVisitor;

        for (int i = 0, n = submits.size(); i < n; i++) {
            NameTagFeatureRenderer.Submit submit = submits.get(i);
            Matrix4fc pose = submit.pose();
            int light = submit.lightCoords();
            Font.DisplayMode displayMode = submit.displayMode();
            boolean eligible = (displayMode == Font.DisplayMode.NORMAL
                    || displayMode == Font.DisplayMode.SEE_THROUGH);

            if (eligible && dx12_isAffinePose(pose)) {
                boolean seeThrough = (displayMode == Font.DisplayMode.SEE_THROUGH);
                Component text = submit.text();
                float x = submit.x();
                float y = submit.y();
                int color = submit.color();
                int bgColor = submit.backgroundColor();
                int xBits = x == 0.0f ? 0 : Float.floatToRawIntBits(x);
                int yBits = y == 0.0f ? 0 : Float.floatToRawIntBits(y);
                int hash = dx12_computeTagHash(text, xBits, yBits, color, bgColor);

                CachedTagQuads cached = dx12_lookupTagCache(hash, text, xBits, yBits, color, bgColor, tick);
                if (cached != null) {
                    if (cached.count > 0
                            && !dx12_flushCached(cached, pose, light, seeThrough, mgr)
                            && !dx12_fullWarnLogged) {
                        dx12_fullWarnLogged = true;
                        System.err.println("[dx12-gpu-text] World text buffer full; dropping excess name tag quads");
                    }
                    continue;
                }

                FormattedCharSequence seq = text.getVisualOrderText();
                Font.PreparedText prepared = font.prepareText(seq, x, y, color, false, false, bgColor);
                capture.reset(DX12_IDENTITY_POSE, 0, seeThrough);
                try {
                    prepared.visit(capture);
                } catch (Throwable t) {
                    capture.aborted = true;
                    if (!dx12_captureErrorLogged) {
                        dx12_captureErrorLogged = true;
                        System.err.println("[dx12-gpu-text] NameTagFeatureRenderer visit error: " + t);
                    }
                }
                if (!capture.aborted) {
                    if (capture.quadCount > 0) {
                        if (!this.dx12_obfuscationCheck.hasObfuscation(seq)) {
                            dx12_storeTagCache(hash, text, xBits, yBits, color, bgColor, tick, capture.snapshotLocal());
                        }
                        if (!capture.flushTransformedToManager(pose, light, seeThrough, mgr) && !dx12_fullWarnLogged) {
                            dx12_fullWarnLogged = true;
                            System.err.println("[dx12-gpu-text] World text buffer full; dropping excess name tag quads");
                        }
                    }
                    continue;
                }

                fallback.prepare(pose, light, displayMode);
                prepared.visit(fallback);
                continue;
            }

            Font.PreparedText prepared = font.prepareText(
                    submit.text().getVisualOrderText(),
                    submit.x(),
                    submit.y(),
                    submit.color(),
                    false,
                    false,
                    submit.backgroundColor());

            if (eligible) {
                boolean seeThrough = (displayMode == Font.DisplayMode.SEE_THROUGH);
                capture.reset(pose, light, seeThrough);
                try {
                    prepared.visit(capture);
                } catch (Throwable t) {
                    capture.aborted = true;
                    if (!dx12_captureErrorLogged) {
                        dx12_captureErrorLogged = true;
                        System.err.println("[dx12-gpu-text] NameTagFeatureRenderer visit error: " + t);
                    }
                }
                if (!capture.aborted) {
                    if (capture.quadCount > 0 && !capture.flushToManager(mgr) && !dx12_fullWarnLogged) {
                        dx12_fullWarnLogged = true;
                        System.err.println("[dx12-gpu-text] World text buffer full; dropping excess name tag quads");
                    }
                    continue;
                }
            }

            fallback.prepare(pose, light, displayMode);
            prepared.visit(fallback);
        }

        ci.cancel();
    }

    @Unique
    private static boolean dx12_isAffinePose(Matrix4fc pose) {
        return pose.m03() == 0.0f && pose.m13() == 0.0f && pose.m23() == 0.0f && pose.m33() == 1.0f;
    }

    @Unique
    private static int dx12_computeTagHash(Component text, int xBits, int yBits, int color, int bgColor) {
        int h = text.hashCode();
        h = 31 * h + xBits;
        h = 31 * h + yBits;
        h = 31 * h + color;
        return 31 * h + bgColor;
    }

    @Unique
    private CachedTagQuads dx12_lookupTagCache(
            int hash, Component text, int xBits, int yBits, int color, int bgColor, int tick) {
        int set = (hash ^ (hash >>> 16)) & DX12_TAG_CACHE_SET_MASK;
        int s0 = set << 1;
        Component c0 = this.dx12_tagText[s0];
        if (c0 != null
                && this.dx12_tagHash[s0] == hash
                && this.dx12_tagXBits[s0] == xBits
                && this.dx12_tagYBits[s0] == yBits
                && this.dx12_tagColor[s0] == color
                && this.dx12_tagBgColor[s0] == bgColor
                && (tick - this.dx12_tagRefreshTick[s0]) < DX12_TAG_CACHE_TTL
                && (c0 == text || c0.equals(text))) {
            this.dx12_tagLru[set] = 1;
            return this.dx12_tagQuads[s0];
        }
        int s1 = s0 + 1;
        Component c1 = this.dx12_tagText[s1];
        if (c1 != null
                && this.dx12_tagHash[s1] == hash
                && this.dx12_tagXBits[s1] == xBits
                && this.dx12_tagYBits[s1] == yBits
                && this.dx12_tagColor[s1] == color
                && this.dx12_tagBgColor[s1] == bgColor
                && (tick - this.dx12_tagRefreshTick[s1]) < DX12_TAG_CACHE_TTL
                && (c1 == text || c1.equals(text))) {
            this.dx12_tagLru[set] = 0;
            return this.dx12_tagQuads[s1];
        }
        return null;
    }

    @Unique
    private void dx12_storeTagCache(
            int hash, Component text, int xBits, int yBits, int color, int bgColor,
            int tick, CachedTagQuads quads) {
        int set = (hash ^ (hash >>> 16)) & DX12_TAG_CACHE_SET_MASK;
        int way = this.dx12_tagLru[set] & 1;
        int slot = (set << 1) + way;
        // Snapshot Component copy so we never hold a live reference to a dead entity's mutable tag.
        this.dx12_tagText[slot] = text.copy();
        this.dx12_tagXBits[slot] = xBits;
        this.dx12_tagYBits[slot] = yBits;
        this.dx12_tagColor[slot] = color;
        this.dx12_tagBgColor[slot] = bgColor;
        this.dx12_tagHash[slot] = hash;
        this.dx12_tagRefreshTick[slot] = tick;
        this.dx12_tagQuads[slot] = quads;
        this.dx12_tagLru[set] = (byte) (way ^ 1);
    }

    @Unique
    private void dx12_clearTagCache() {
        Arrays.fill(this.dx12_tagText, null);
        Arrays.fill(this.dx12_tagQuads, null);
        Arrays.fill(this.dx12_tagLru, (byte) 0);
    }

    @Unique
    private static boolean dx12_flushCached(
            CachedTagQuads cached, Matrix4fc pose, int light, boolean seeThrough, GpuUiTextManager mgr) {
        float m00 = pose.m00(), m01 = pose.m01(), m02 = pose.m02();
        float m10 = pose.m10(), m11 = pose.m11(), m12 = pose.m12();
        float m20 = pose.m20(), m21 = pose.m21(), m22 = pose.m22();
        float m30 = pose.m30(), m31 = pose.m31(), m32 = pose.m32();
        int glyphFlags = seeThrough ? 1 : 0;
        boolean allOk = true;
        for (int i = 0, n = cached.count; i < n; i++) {
            float lx = cached.ox[i], ly = cached.oy[i], lz = cached.oz[i];
            float lrx = cached.rx[i], lry = cached.ry[i], lrz = cached.rz[i];
            float lux = cached.ux[i], luy = cached.uy[i], luz = cached.uz[i];
            int qFlags = cached.isEffect[i] ? 2 : glyphFlags;
            if (!mgr.captureGlyph(
                    cached.texHandles[i],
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
                    cached.colors[i],
                    cached.u0[i], cached.v0[i], cached.u1[i], cached.v1[i])) {
                allOk = false;
            }
        }
        return allOk;
    }

    @Unique
    private static final class CachedTagQuads {
        final int count;
        final long[] texHandles;
        final float[] ox, oy, oz;
        final float[] rx, ry, rz;
        final float[] ux, uy, uz;
        final float[] u0, v0, u1, v1;
        final int[] colors;
        final boolean[] isEffect;

        CachedTagQuads(
                int count,
                long[] texHandles,
                float[] ox, float[] oy, float[] oz,
                float[] rx, float[] ry, float[] rz,
                float[] ux, float[] uy, float[] uz,
                float[] u0, float[] v0, float[] u1, float[] v1,
                int[] colors,
                boolean[] isEffect) {
            this.count = count;
            this.texHandles = texHandles;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.rx = rx;
            this.ry = ry;
            this.rz = rz;
            this.ux = ux;
            this.uy = uy;
            this.uz = uz;
            this.u0 = u0;
            this.v0 = v0;
            this.u1 = u1;
            this.v1 = v1;
            this.colors = colors;
            this.isEffect = isEffect;
        }
    }

    @Unique
    private static final class ObfuscationCheckSink implements FormattedCharSink {
        private boolean found;

        boolean hasObfuscation(FormattedCharSequence seq) {
            this.found = false;
            seq.accept(this);
            return this.found;
        }

        @Override
        public boolean accept(int index, Style style, int codePoint) {
            if (style.isObfuscated()) {
                this.found = true;
                return false;
            }
            return true;
        }
    }

    @Unique
    private final class FallbackVisitor implements Font.GlyphVisitor {
        private final Matrix4f pose = new Matrix4f();
        private int lightCoords = 15728880;
        private Font.DisplayMode displayMode = Font.DisplayMode.NORMAL;

        void prepare(Matrix4fc pose, int lightCoords, Font.DisplayMode displayMode) {
            this.pose.set(pose);
            this.lightCoords = lightCoords;
            this.displayMode = displayMode;
        }

        @Override
        public void acceptRenderable(TextRenderable renderable) {
            VertexConsumer vc = NameTagFeatureRendererGpuMixin.this.getVertexBuilder(
                    renderable.renderType(this.displayMode));
            renderable.render(this.pose, vc, this.lightCoords, false);
        }
    }

    @Unique
    private static final class QuadCaptureVisitor implements Font.GlyphVisitor, VertexConsumer {
        private static final int MAX_QUADS = 256;

        final long[] texHandles = new long[MAX_QUADS];
        final float[] ox = new float[MAX_QUADS];
        final float[] oy = new float[MAX_QUADS];
        final float[] oz = new float[MAX_QUADS];
        final float[] rx = new float[MAX_QUADS];
        final float[] ry = new float[MAX_QUADS];
        final float[] rz = new float[MAX_QUADS];
        final float[] ux = new float[MAX_QUADS];
        final float[] uy = new float[MAX_QUADS];
        final float[] uz = new float[MAX_QUADS];
        final float[] u0 = new float[MAX_QUADS];
        final float[] v0 = new float[MAX_QUADS];
        final float[] u1 = new float[MAX_QUADS];
        final float[] v1 = new float[MAX_QUADS];
        final int[] colors = new int[MAX_QUADS];
        final int[] lights = new int[MAX_QUADS];
        final int[] flags = new int[MAX_QUADS];
        final boolean[] seeThroughArr = new boolean[MAX_QUADS];

        private final float[] vx = new float[4];
        private final float[] vy = new float[4];
        private final float[] vz = new float[4];
        private final float[] vu = new float[4];
        private final float[] vv = new float[4];
        private final int[] vc = new int[4];
        private final int[] vl = new int[4];

        private int vertIdx;
        private int curVert = -1;
        int quadCount;
        boolean aborted;

        private Matrix4fc pose;
        private int submitLight;
        private boolean submitSeeThrough;
        private long currentTexHandle;
        private int currentFlags;

        void reset(Matrix4fc pose, int light, boolean seeThrough) {
            this.pose = pose;
            this.submitLight = light;
            this.submitSeeThrough = seeThrough;
            this.quadCount = 0;
            this.vertIdx = 0;
            this.curVert = -1;
            this.aborted = false;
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

        boolean flushToManager(GpuUiTextManager mgr) {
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

        boolean flushTransformedToManager(Matrix4fc pose, int light, boolean seeThrough, GpuUiTextManager mgr) {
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

        CachedTagQuads snapshotLocal() {
            int n = this.quadCount;
            boolean[] isEffect = new boolean[n];
            for (int i = 0; i < n; i++) {
                isEffect[i] = (this.flags[i] == 2);
            }
            return new CachedTagQuads(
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
}
