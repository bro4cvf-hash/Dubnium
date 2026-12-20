package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import com.xgdt.dx12.gui.GpuUiTextConfig;
import com.xgdt.dx12.gui.GpuUiTextManager;
import java.util.List;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.feature.TextFeatureRenderer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 6: Conservative, zero-alloc GPU instancing capture for 3D world text
 * ({@link TextFeatureRenderer}, e.g. signs and display text entities).
 *
 * <p>Falls back cleanly to vanilla {@code getVertexBuilder} for outlined text,
 * {@code POLYGON_OFFSET}, non-{@link Dx12GpuTextureView} font atlases, oversized submits,
 * or any capture failure. Leaves {@code SignTextCullingMixin} and
 * {@code FontPrepareCacheMixin} completely untouched.
 */
@Mixin(TextFeatureRenderer.class)
public abstract class TextFeatureRendererGpuMixin
        extends RenderTypeFeatureRenderer<TextFeatureRenderer.Submit> {

    @Unique
    private final QuadCaptureVisitor dx12_captureVisitor = new QuadCaptureVisitor();

    @Unique
    private final FallbackVisitor dx12_fallbackVisitor = new FallbackVisitor();

    @Unique
    private static boolean dx12_captureErrorLogged;

    @Unique
    private static boolean dx12_fullWarnLogged;

    @Inject(method = "buildGroup", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_captureWorldText(
            FeatureFrameContext context,
            List<TextFeatureRenderer.Submit> submits,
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
                System.err.println("[dx12-gpu-text] TextFeatureRenderer init error: " + t);
            }
            return;
        }

        Font font = context.font();
        QuadCaptureVisitor capture = this.dx12_captureVisitor;
        FallbackVisitor fallback = this.dx12_fallbackVisitor;

        for (int i = 0, n = submits.size(); i < n; i++) {
            TextFeatureRenderer.Submit submit = submits.get(i);
            Matrix4fc pose = submit.pose();
            int light = submit.lightCoords();
            Font.DisplayMode displayMode = submit.displayMode();

            if (submit.outlineColor() != 0) {
                // Outlined 8x text uses POLYGON_OFFSET; render via vanilla path.
                Font.PreparedText outline = font.prepare8xTextOutline(
                        submit.string(), submit.x(), submit.y(), submit.outlineColor());
                Font.PreparedText inner = font.prepareText(
                        submit.string(), submit.x(), submit.y(), submit.color(), false, false, 0);
                fallback.prepare(pose, light, Font.DisplayMode.NORMAL);
                outline.visit(fallback);
                fallback.prepare(pose, light, Font.DisplayMode.POLYGON_OFFSET);
                inner.visit(fallback);
                continue;
            }

            Font.PreparedText prepared = font.prepareText(
                    submit.string(),
                    submit.x(),
                    submit.y(),
                    submit.color(),
                    submit.dropShadow(),
                    false,
                    submit.backgroundColor());

            boolean eligible = (displayMode == Font.DisplayMode.NORMAL
                    || displayMode == Font.DisplayMode.SEE_THROUGH);
            if (eligible) {
                boolean seeThrough = (displayMode == Font.DisplayMode.SEE_THROUGH);
                capture.reset(pose, light, seeThrough);
                try {
                    prepared.visit(capture);
                } catch (Throwable t) {
                    capture.aborted = true;
                    if (!dx12_captureErrorLogged) {
                        dx12_captureErrorLogged = true;
                        System.err.println("[dx12-gpu-text] TextFeatureRenderer visit error: " + t);
                    }
                }
                if (!capture.aborted) {
                    if (capture.quadCount > 0 && !capture.flushToManager(mgr) && !dx12_fullWarnLogged) {
                        dx12_fullWarnLogged = true;
                        System.err.println("[dx12-gpu-text] World text buffer full; dropping excess quads");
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
            VertexConsumer vc = TextFeatureRendererGpuMixin.this.getVertexBuilder(
                    renderable.renderType(this.displayMode));
            renderable.render(this.pose, vc, this.lightCoords, false);
        }
    }

    /**
     * Zero-alloc visitor &amp; {@link VertexConsumer} that captures exact transformed glyph quads
     * (including bold/italic shear/drop shadow/effects) without needing package-private record
     * accessors on {@code BakedSheetGlyph}.
     */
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

    /**
     * Ensures {@link GpuUiTextManager} has an active frame before world text groups are built.
     */
    @Mixin(FeatureRenderDispatcher.class)
    public abstract static class DispatcherMixin {

        @Unique
        private static boolean dx12_beginErrorLogged;

        @Inject(method = "prepareFrame", at = @At("HEAD"), remap = false)
        private void dx12_gpuWorldTextBeginFrame(
                SubmitNodeStorage submitNodeStorage,
                CallbackInfoReturnable<FeatureRenderDispatcher.PreparedFrame> cir) {
            try {
                if (!GpuUiTextConfig.shouldUseGpuWorldText()) {
                    return;
                }
                GpuUiTextManager mgr = GpuUiTextManager.getInstance();
                if (mgr.ensureInitialized() && !mgr.isInFrame()) {
                    mgr.beginFrame();
                }
            } catch (Throwable t) {
                if (!dx12_beginErrorLogged) {
                    dx12_beginErrorLogged = true;
                    System.err.println("[dx12-gpu-text] prepareFrame beginFrame error: " + t);
                }
            }
        }
    }

    /**
     * Flushes captured 3D world text (signs, name tags, display text) at the end of
     * {@code PreparedFrame#executeTranslucent()} inside a LOAD render pass, stacking cleanly
     * with {@code FeatureRenderDispatcherGpuEntityMixin}.
     */
    @Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
    public abstract static class PreparedFrameMixin {

        @Shadow
        private FeatureFrameContext context;

        @Unique
        private static final Matrix4f DX12_VIEW_PROJ = new Matrix4f();

        @Unique
        private static boolean dx12_flushErrorLogged;

        @Inject(method = "executeTranslucent", at = @At("RETURN"), remap = false)
        private void dx12_flushWorldText(CallbackInfo ci) {
            try {
                if (!GpuUiTextConfig.shouldUseGpuWorldText()) {
                    return;
                }
                GpuUiTextManager mgr = GpuUiTextManager.getInstance();
                if (mgr.getGlyphCount() <= 0) {
                    return;
                }
                Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
                if (encoder == null || encoder.dx12HasActiveRenderPass()) {
                    return;
                }
                encoder.dx12EnsureListOpen();
                long cmdCtx = encoder.dx12NativeHandle();
                if (cmdCtx == 0L) {
                    return;
                }
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.gameRenderer == null) {
                    return;
                }
                RenderTarget rt = mc.gameRenderer.mainRenderTarget();
                Camera camera = mc.gameRenderer.mainCamera();
                if (rt == null || rt.width <= 0 || rt.height <= 0 || camera == null) {
                    return;
                }
                if (!(rt.getColorTexture() instanceof Dx12GpuTexture colorTex)) {
                    return;
                }
                long lightmapHandle = dx12_getLightmapHandle(mc);
                if (lightmapHandle == 0L) {
                    return;
                }

                camera.getViewRotationProjectionMatrix(DX12_VIEW_PROJ);
                long depthHandle = (rt.getDepthTexture() instanceof Dx12GpuTexture depthTex)
                        ? depthTex.handle()
                        : 0L;
                boolean hasDepth = depthHandle != 0L;
                boolean flipY = false;

                // setFrameUniforms only writes to the mapped UPLOAD CBV ring (no barriers/copies),
                // so we can stay inside the open sticky render pass.
                if (!mgr.prepareDraw(cmdCtx, DX12_VIEW_PROJ, rt.width, rt.height, flipY)) {
                    return;
                }

                if (Dx12StickyPass.ensure(encoder, colorTex.handle(), depthHandle, rt.width, rt.height)) {
                    try {
                        mgr.flushWorldText(cmdCtx, lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                    } catch (Throwable t) {
                        Dx12StickyPass.flushIfOpen(encoder);
                        throw t;
                    }
                }
            } catch (Throwable t) {
                if (!dx12_flushErrorLogged) {
                    dx12_flushErrorLogged = true;
                    System.err.println("[dx12-gpu-text] executeTranslucent flush error: " + t);
                }
            }
        }

        @Unique
        private long dx12_getLightmapHandle(Minecraft mc) {
            GpuTextureView view = (this.context != null)
                    ? this.context.lightmap()
                    : mc.gameRenderer.lightmap();
            if (view instanceof Dx12GpuTextureView dx12Lm) {
                return dx12Lm.handle();
            }
            return 0L;
        }
    }
}
