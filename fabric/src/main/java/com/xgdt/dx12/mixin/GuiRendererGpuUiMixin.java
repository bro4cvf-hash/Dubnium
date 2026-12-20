package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.gui.GpuUiTextConfig;
import com.xgdt.dx12.gui.GpuUiTextManager;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GlyphRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.joml.Matrix3x2fc;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 1: Conservative, zero-allocation GPU-driven 2D UI quad capture for {@link GuiRenderer}.
 *
 * <p>Intercepts axis-aligned {@link BlitRenderState}, {@link ColoredRectangleRenderState}, and
 * (when {@code dx12.gpuHudText=true}) rectangular {@link GlyphRenderState} elements, recording
 * them into {@link GpuUiTextManager} as ordered segments alongside vanilla fallback draws so
 * draw/Z-order is strictly preserved across both {@code BEFORE_BLUR} and {@code AFTER_BLUR} ranges.
 *
 * <p>Verified against MC 26.2 bytecode:
 * <ul>
 *   <li>{@code GuiRenderer.guiProjection.setupOrtho(1000.0f, 11000.0f, windowW / guiScale, windowH / guiScale, true)}</li>
 *   <li>{@code ColoredRectangleRenderState.buildVertices}: top verts ({@code y0}) = {@code col1}, bottom verts ({@code y1}) = {@code col2}</li>
 *   <li>{@code BlitRenderState.buildVertices}: ({@code x0,y0})->({@code u0,v0}), ({@code x0,y1})->({@code u0,v1}), ({@code x1,y1})->({@code u1,v1}), ({@code x1,y0})->({@code u1,v0})</li>
 *   <li>{@code TextureSetup} accessors are named {@code texure0()/texure1()/texure2()}</li>
 * </ul>
 */
@Mixin(value = GuiRenderer.class, remap = false)
public abstract class GuiRendererGpuUiMixin {

    @Shadow
    @Final
    private List<?> draws;

    @Shadow
    private int firstDrawIndexAfterBlur;

    @Shadow
    @Final
    private Projection guiProjection;

    @Shadow
    @Final
    private ProjectionMatrixBuffer guiProjectionMatrixBuffer;

    @Shadow
    private StagedVertexBuffer.Draw previousDraw;

    @Shadow
    private void executeDrawRange(Supplier<String> name, RenderTarget target,
                                  GpuBufferSlice dynamicTransforms, int start, int end) {
        throw new AssertionError();
    }

    @Unique
    private static final Supplier<String> DX12_BEFORE_BLUR_LABEL = () -> "GUI before blur";

    @Unique
    private static final Supplier<String> DX12_AFTER_BLUR_LABEL = () -> "GUI after blur";

    @Unique
    private static final int DX12_SEG_INIT_CAP = 64;

    @Unique
    private static final byte DX12_SEG_GPU = 0;

    @Unique
    private static final byte DX12_SEG_VANILLA = 1;

    @Unique
    private static boolean dx12_errorLogged;

    // Reusable per-frame ordered segment arrays (zero per-frame allocations)
    @Unique
    private byte[] dx12_segKind = new byte[DX12_SEG_INIT_CAP];

    @Unique
    private int[] dx12_segStart = new int[DX12_SEG_INIT_CAP];

    @Unique
    private int[] dx12_segCount = new int[DX12_SEG_INIT_CAP];

    @Unique
    private int dx12_segTotal = 0;

    @Unique
    private int dx12_segAfterBlurStart = 0;

    @Unique
    private int dx12_gpuQuadTotal = 0;

    @Unique
    private boolean dx12_captureActive = false;

    @Unique
    private boolean dx12_hudTextAllowed = false;

    @Unique
    private GpuUiTextManager dx12_mgr;

    @Unique
    private boolean dx12_inBeforeBlur = true;

    @Unique
    private boolean dx12_openGpuSeg = false;

    @Unique
    private boolean dx12_openVanillaSeg = false;

    @Unique
    private int dx12_vanillaDrawsBefore = 0;

    @Unique
    private int dx12_rtWidth = 0;

    @Unique
    private int dx12_rtHeight = 0;

    @Unique
    private float dx12_scaleX = 1.0f;

    @Unique
    private float dx12_scaleY = 1.0f;

    @Unique
    private static final int DX12_TEX_CACHE_SIZE = 64;

    @Unique
    private static final int DX12_TEX_CACHE_MASK = DX12_TEX_CACHE_SIZE - 1;

    @Unique
    private final long[] dx12_texCacheHandles = new long[DX12_TEX_CACHE_SIZE];

    @Unique
    private final int[] dx12_texCacheSlots = new int[DX12_TEX_CACHE_SIZE];

    @Unique
    private final Matrix4f dx12_tmpPose4f = new Matrix4f();

    @Unique
    private final Matrix4f dx12_tmpTransform = new Matrix4f();

    @Unique
    private final long[] dx12_colorTex = new long[1];

    @Unique
    private final int[] dx12_colorMips = new int[1];

    @Unique
    private final byte[] dx12_clearFlags = new byte[1];

    @Unique
    private final float[] dx12_clearColors = new float[4];

    @Unique
    private final GlyphCaptureConsumer dx12_glyphConsumer = new GlyphCaptureConsumer();

    @Inject(method = "prepare", at = @At("HEAD"))
    private void dx12_gpuUiPrepareHead(CallbackInfo ci) {
        dx12_resetFrameState();
        this.dx12_captureActive = false;
        try {
            if (!GpuUiTextConfig.shouldUseGpuHud()) {
                return;
            }
            if (Dx12Device.sharedEncoder() == null) {
                return;
            }
            GpuUiTextManager mgr = GpuUiTextManager.getInstance();
            if (!mgr.ensureInitialized()) {
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.gameRenderer == null) {
                return;
            }
            RenderTarget rt = mc.gameRenderer.mainRenderTarget();
            WindowRenderState window = mc.gameRenderer.gameRenderState().windowRenderState;
            if (rt == null || rt.width <= 0 || rt.height <= 0
                    || window == null || window.width <= 0 || window.height <= 0 || window.guiScale <= 0) {
                return;
            }
            if (!(rt.getColorTexture() instanceof Dx12GpuTexture)) {
                return;
            }
            float guiW = (float) window.width / (float) window.guiScale;
            float guiH = (float) window.height / (float) window.guiScale;
            if (guiW <= 0.0f || guiH <= 0.0f) {
                return;
            }
            this.dx12_rtWidth = rt.width;
            this.dx12_rtHeight = rt.height;
            this.dx12_scaleX = (float) rt.width / guiW;
            this.dx12_scaleY = (float) rt.height / guiH;
            this.dx12_mgr = mgr;
            this.dx12_hudTextAllowed = GpuUiTextConfig.shouldUseGpuHudText();
            mgr.clearUiQuadsOnly();
            this.dx12_captureActive = true;
        } catch (Throwable t) {
            dx12_logOnce("prepare init error", t);
            this.dx12_captureActive = false;
        }
    }

    @Inject(method = "addElementsToMeshes", at = @At("HEAD"))
    private void dx12_gpuUiRangeHead(GuiRenderState.TraverseRange range, CallbackInfo ci) {
        this.dx12_openGpuSeg = false;
        this.dx12_openVanillaSeg = false;
        this.dx12_vanillaDrawsBefore = 0;
        if (range == GuiRenderState.TraverseRange.BEFORE_BLUR) {
            this.dx12_inBeforeBlur = true;
            this.dx12_segTotal = 0;
            this.dx12_segAfterBlurStart = 0;
            this.dx12_gpuQuadTotal = 0;
        } else {
            this.dx12_inBeforeBlur = false;
            this.dx12_segAfterBlurStart = this.dx12_segTotal;
        }
    }

    @Inject(method = "addElementToMesh", at = @At("HEAD"), cancellable = true)
    private void dx12_gpuUiAddElement(GuiElementRenderState element, CallbackInfo ci) {
        if (!this.dx12_captureActive || element == null) {
            return;
        }
        try {
            GpuUiTextManager mgr = this.dx12_mgr != null ? this.dx12_mgr : GpuUiTextManager.getInstance();
            int captureResult = dx12_tryCaptureElement(element, mgr);
            if (captureResult == 1) {
                // Captured as a GPU quad
                int quadIdxAfter = mgr.getUiQuadCount();
                if (!this.dx12_openGpuSeg) {
                    this.dx12_openVanillaSeg = false;
                    dx12_pushSegment(DX12_SEG_GPU, quadIdxAfter - 1, 1);
                    this.dx12_openGpuSeg = true;
                } else {
                    this.dx12_segCount[this.dx12_segTotal - 1]++;
                }
                this.dx12_gpuQuadTotal++;
                ci.cancel();
                return;
            } else if (captureResult == 2) {
                // Fully clipped out by empty scissor; safe to skip
                ci.cancel();
                return;
            }
        } catch (Throwable t) {
            dx12_logOnce("capture element error", t);
        }

        // Vanilla fallback: break previousDraw batching if a GPU segment just ended
        // so the vanilla Draw starts strictly AFTER the GPU segment.
        this.dx12_vanillaDrawsBefore = this.draws.size();
        if (this.dx12_openGpuSeg) {
            this.previousDraw = null;
            this.dx12_openGpuSeg = false;
        }
    }

    @Inject(method = "addElementToMesh", at = @At("RETURN"))
    private void dx12_gpuUiAddElementReturn(GuiElementRenderState element, CallbackInfo ci) {
        if (!this.dx12_captureActive) {
            return;
        }
        int drawCount = this.draws.size();
        if (drawCount <= this.dx12_vanillaDrawsBefore) {
            return;
        }
        if (!this.dx12_openVanillaSeg) {
            dx12_pushSegment(DX12_SEG_VANILLA, this.dx12_vanillaDrawsBefore, drawCount);
            this.dx12_openVanillaSeg = true;
        } else {
            // For vanilla segments, segStart=firstDrawIdx, segCount=exclusiveEndDrawIdx
            this.dx12_segCount[this.dx12_segTotal - 1] = drawCount;
        }
    }

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true)
    private void dx12_gpuUiDraw(CallbackInfo ci) {
        if (!this.dx12_captureActive || this.dx12_gpuQuadTotal <= 0) {
            return;
        }
        GpuUiTextManager mgr = GpuUiTextManager.getInstance();
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        Minecraft mc = Minecraft.getInstance();
        if (encoder == null || mc == null || mc.gameRenderer == null || encoder.dx12HasActiveRenderPass()) {
            return;
        }
        RenderTarget target = mc.gameRenderer.mainRenderTarget();
        if (target == null || target.width <= 0 || target.height <= 0
                || !(target.getColorTexture() instanceof Dx12GpuTexture colorTex)) {
            return;
        }

        try {
            WindowRenderState window = mc.gameRenderer.gameRenderState().windowRenderState;
            this.guiProjection.setupOrtho(
                    1000.0f,
                    11000.0f,
                    (float) window.width / (float) window.guiScale,
                    (float) window.height / (float) window.guiScale,
                    true);
            RenderSystem.setProjectionMatrix(
                    this.guiProjectionMatrixBuffer.getBuffer(this.guiProjection),
                    ProjectionType.ORTHOGRAPHIC);
            GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms()
                    .writeTransform(this.dx12_tmpTransform.identity().setTranslation(0.0f, 0.0f, -11000.0f));

            encoder.dx12EnsureListOpen();
            long cmdCtx = encoder.dx12NativeHandle();
            if (cmdCtx == 0L) {
                dx12_logOnce("dx12NativeHandle() returned 0 in draw()", new IllegalStateException("null cmdCtx"));
                return;
            }
            mgr.ensureNativeFrameStarted();
            if (!mgr.prepareHud(cmdCtx, target.width, target.height)) {
                dx12_logOnce("prepareHud returned false", new IllegalStateException("prepareHud failed"));
                return;
            }

            long depthHandle = (target.useDepth && target.getDepthTexture() instanceof Dx12GpuTexture dt)
                    ? dt.handle()
                    : 0L;
            boolean hasDepth = depthHandle != 0L;
            this.dx12_colorTex[0] = colorTex.handle();

            // 1. Replay BEFORE_BLUR segments in exact submission order
            dx12_replaySegments(0, this.dx12_segAfterBlurStart, DX12_BEFORE_BLUR_LABEL,
                    target, dynamicTransforms, encoder, cmdCtx, mgr, depthHandle, hasDepth);

            // 2. If AFTER_BLUR has any segments, clear depth & run blur just like vanilla GuiRenderer.draw()
            if (this.dx12_segAfterBlurStart < this.dx12_segTotal) {
                if (target.getDepthTexture() != null) {
                    RenderSystem.getDevice().createCommandEncoder()
                            .clearDepthTexture(target.getDepthTexture(), 0.0);
                }
                mc.gameRenderer.processBlurEffect();
                dx12_replaySegments(this.dx12_segAfterBlurStart, this.dx12_segTotal, DX12_AFTER_BLUR_LABEL,
                        target, dynamicTransforms, encoder, cmdCtx, mgr, depthHandle, hasDepth);
            }

            ci.cancel();
        } catch (Throwable t) {
            dx12_logOnce("draw replay error", t);
        } finally {
            mgr.clearUiQuadsOnly();
            mgr.endHudFrame();
            dx12_resetFrameState();
        }
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void dx12_gpuUiRenderReturn(CallbackInfo ci) {
        if (this.dx12_gpuQuadTotal > 0 || this.dx12_captureActive) {
            GpuUiTextManager.getInstance().clearUiQuadsOnly();
            dx12_resetFrameState();
        }
    }

    @Unique
    private void dx12_replaySegments(
            int segBegin, int segEnd, Supplier<String> label,
            RenderTarget target, GpuBufferSlice dynamicTransforms,
            Dx12CommandEncoderBackend encoder, long cmdCtx,
            GpuUiTextManager mgr, long depthHandle, boolean hasDepth) {
        for (int i = segBegin; i < segEnd; i++) {
            if (this.dx12_segKind[i] == DX12_SEG_GPU) {
                int quadStart = this.dx12_segStart[i];
                int quadCount = this.dx12_segCount[i];
                if (quadCount <= 0) {
                    continue;
                }
                encoder.dx12EnsureListOpen();
                boolean passStarted = false;
                try {
                    Dx12Native.dx12BeginRenderPass(
                            cmdCtx, this.dx12_colorTex, this.dx12_colorMips,
                            this.dx12_clearFlags, this.dx12_clearColors,
                            depthHandle, 0, (byte) 0, 0.0,
                            0, 0, target.width, target.height);
                    passStarted = true;
                    if (!mgr.flushUiQuadRange(cmdCtx, quadStart, quadCount, target.width, target.height, hasDepth)
                            && !dx12_errorLogged) {
                        dx12_logOnce("flushUiQuadRange returned false (start=" + quadStart
                                + " count=" + quadCount + " seg=" + i + "/" + segEnd + ")",
                                new IllegalStateException("renderUiQuads failed"));
                    }
                } finally {
                    if (passStarted) {
                        Dx12Native.dx12EndRenderPass(cmdCtx);
                        encoder.dx12InvalidatePipelineCache();
                    }
                }
            } else {
                int drawStart = this.dx12_segStart[i];
                int drawEnd = this.dx12_segCount[i];
                if (drawEnd > drawStart) {
                    this.executeDrawRange(label, target, dynamicTransforms, drawStart, drawEnd);
                }
            }
        }
    }

    /**
     * @return {@code 0} = vanilla fallback, {@code 1} = captured into GPU staging, {@code 2} = clipped empty (skip)
     */
    @Unique
    private int dx12_tryCaptureElement(GuiElementRenderState element, GpuUiTextManager mgr) {
        if (element instanceof BlitRenderState blit) {
            return dx12_captureBlit(blit, mgr);
        }
        if (element instanceof ColoredRectangleRenderState rect) {
            return dx12_captureColoredRect(rect, mgr);
        }
        if (element instanceof GlyphRenderState glyph && this.dx12_hudTextAllowed) {
            return dx12_captureGlyph(glyph, mgr);
        }
        return 0;
    }

    @Unique
    private int dx12_captureBlit(BlitRenderState blit, GpuUiTextManager mgr) {
        RenderPipeline pipeline = blit.pipeline();
        if (pipeline != RenderPipelines.GUI_TEXTURED
                && pipeline != RenderPipelines.GUI_OPAQUE_TEXTURED_BACKGROUND) {
            return 0;
        }
        TextureSetup ts = blit.textureSetup();
        if (ts == null || ts.texure1() != null || ts.texure2() != null) {
            return 0;
        }
        GpuTextureView tv0 = ts.texure0();
        if (!(tv0 instanceof Dx12GpuTextureView dx12Tv)) {
            return 0;
        }
        long handle = dx12Tv.handle();
        if (handle == 0L) {
            return 0;
        }
        Matrix3x2fc pose = blit.pose();
        if (pose == null || pose.m01() != 0.0f || pose.m10() != 0.0f
                || pose.m00() < 0.0f || pose.m11() < 0.0f) {
            return 0;
        }

        int scMinX = 0;
        int scMinY = 0;
        int scMaxX = this.dx12_rtWidth;
        int scMaxY = this.dx12_rtHeight;
        ScreenRectangle scissor = blit.scissorArea();
        if (scissor != null) {
            scMinX = Math.max(0, (int) Math.floor(scissor.left() * this.dx12_scaleX));
            scMinY = Math.max(0, (int) Math.floor(scissor.top() * this.dx12_scaleY));
            scMaxX = Math.min(this.dx12_rtWidth, (int) Math.ceil(scissor.right() * this.dx12_scaleX));
            scMaxY = Math.min(this.dx12_rtHeight, (int) Math.ceil(scissor.bottom() * this.dx12_scaleY));
            if (scMaxX <= scMinX || scMaxY <= scMinY) {
                return 2;
            }
        }

        int slot = dx12_resolveTexSlot(mgr, handle);
        if (slot < 0) {
            return 0;
        }

        float m00 = pose.m00();
        float m11 = pose.m11();
        float m20 = pose.m20();
        float m21 = pose.m21();
        float rx0 = Math.round((blit.x0() * m00 + m20) * this.dx12_scaleX);
        float ry0 = Math.round((blit.y0() * m11 + m21) * this.dx12_scaleY);
        float rx1 = Math.round((blit.x1() * m00 + m20) * this.dx12_scaleX);
        float ry1 = Math.round((blit.y1() * m11 + m21) * this.dx12_scaleY);
        int color = blit.color();
        return mgr.captureUiQuad(
                rx0, ry0, rx1, ry1,
                blit.u0(), blit.v0(), blit.u1(), blit.v1(),
                scMinX, scMinY, scMaxX, scMaxY,
                color, slot, 0, color) ? 1 : 0;
    }

    @Unique
    private int dx12_captureColoredRect(ColoredRectangleRenderState rect, GpuUiTextManager mgr) {
        if (rect.pipeline() != RenderPipelines.GUI) {
            return 0;
        }
        TextureSetup ts = rect.textureSetup();
        if (ts != null && ts.texure0() != null) {
            return 0;
        }
        Matrix3x2fc pose = rect.pose();
        if (pose == null || pose.m01() != 0.0f || pose.m10() != 0.0f
                || pose.m00() < 0.0f || pose.m11() < 0.0f) {
            return 0;
        }

        int scMinX = 0;
        int scMinY = 0;
        int scMaxX = this.dx12_rtWidth;
        int scMaxY = this.dx12_rtHeight;
        ScreenRectangle scissor = rect.scissorArea();
        if (scissor != null) {
            scMinX = Math.max(0, (int) Math.floor(scissor.left() * this.dx12_scaleX));
            scMinY = Math.max(0, (int) Math.floor(scissor.top() * this.dx12_scaleY));
            scMaxX = Math.min(this.dx12_rtWidth, (int) Math.ceil(scissor.right() * this.dx12_scaleX));
            scMaxY = Math.min(this.dx12_rtHeight, (int) Math.ceil(scissor.bottom() * this.dx12_scaleY));
            if (scMaxX <= scMinX || scMaxY <= scMinY) {
                return 2;
            }
        }

        float m00 = pose.m00();
        float m11 = pose.m11();
        float m20 = pose.m20();
        float m21 = pose.m21();
        float rx0 = Math.round((rect.x0() * m00 + m20) * this.dx12_scaleX);
        float ry0 = Math.round((rect.y0() * m11 + m21) * this.dx12_scaleY);
        float rx1 = Math.round((rect.x1() * m00 + m20) * this.dx12_scaleX);
        float ry1 = Math.round((rect.y1() * m11 + m21) * this.dx12_scaleY);
        int colTop = rect.col1();
        int colBottom = rect.col2();
        int flags = GpuUiTextManager.UI_FLAG_SOLID_NO_TEX
                | (colTop != colBottom ? GpuUiTextManager.UI_FLAG_VERTICAL_GRADIENT : 0);
        return mgr.captureUiQuad(
                rx0, ry0, rx1, ry1,
                0.0f, 0.0f, 0.0f, 0.0f,
                scMinX, scMinY, scMaxX, scMaxY,
                colTop, 0, flags, colBottom) ? 1 : 0;
    }

    @Unique
    private int dx12_captureGlyph(GlyphRenderState glyph, GpuUiTextManager mgr) {
        TextRenderable renderable = glyph.renderable();
        if (renderable == null || renderable.guiPipeline() != RenderPipelines.GUI_TEXT) {
            return 0;
        }
        GpuTextureView tv = renderable.textureView();
        if (!(tv instanceof Dx12GpuTextureView dx12Tv)) {
            return 0;
        }
        long handle = dx12Tv.handle();
        if (handle == 0L) {
            return 0;
        }
        Matrix3x2fc pose = glyph.pose();
        if (pose == null || pose.m01() != 0.0f || pose.m10() != 0.0f
                || pose.m00() < 0.0f || pose.m11() < 0.0f) {
            return 0;
        }

        int scMinX = 0;
        int scMinY = 0;
        int scMaxX = this.dx12_rtWidth;
        int scMaxY = this.dx12_rtHeight;
        ScreenRectangle scissor = glyph.scissorArea();
        if (scissor != null) {
            scMinX = Math.max(0, (int) Math.floor(scissor.left() * this.dx12_scaleX));
            scMinY = Math.max(0, (int) Math.floor(scissor.top() * this.dx12_scaleY));
            scMaxX = Math.min(this.dx12_rtWidth, (int) Math.ceil(scissor.right() * this.dx12_scaleX));
            scMaxY = Math.min(this.dx12_rtHeight, (int) Math.ceil(scissor.bottom() * this.dx12_scaleY));
            if (scMaxX <= scMinX || scMaxY <= scMinY) {
                return 2;
            }
        }

        GlyphCaptureConsumer consumer = this.dx12_glyphConsumer;
        consumer.reset();
        // Fast diagonal+translation pose write (m01 == m10 == 0 verified above; dx12_tmpPose4f stays identity otherwise).
        this.dx12_tmpPose4f.m00(pose.m00()).m11(pose.m11()).m30(pose.m20()).m31(pose.m21());
        renderable.render(this.dx12_tmpPose4f, consumer, 15728880, true);
        if (!consumer.isAxisAlignedQuad()) {
            return 0;
        }
        int slot = dx12_resolveTexSlot(mgr, handle);
        if (slot < 0) {
            return 0;
        }
        float rx0 = Math.round(consumer.vx[0] * this.dx12_scaleX);
        float ry0 = Math.round(consumer.vy[0] * this.dx12_scaleY);
        float rx1 = Math.round(consumer.vx[2] * this.dx12_scaleX);
        float ry1 = Math.round(consumer.vy[2] * this.dx12_scaleY);
        int color = consumer.vc[0];
        return mgr.captureUiQuad(
                rx0, ry0, rx1, ry1,
                consumer.vu[0], consumer.vv[0], consumer.vu[2], consumer.vv[2],
                scMinX, scMinY, scMaxX, scMaxY,
                color, slot, 0, color) ? 1 : 0;
    }

    @Unique
    private int dx12_resolveTexSlot(GpuUiTextManager mgr, long texHandle) {
        long h = texHandle ^ (texHandle >>> 16) ^ (texHandle >>> 32);
        int idx = ((int) h) & DX12_TEX_CACHE_MASK;
        if (this.dx12_texCacheHandles[idx] == texHandle) {
            int cached = this.dx12_texCacheSlots[idx];
            if (cached >= 0) {
                return cached;
            }
        }
        int slot = mgr.registerUiTex(texHandle);
        if (slot >= 0) {
            this.dx12_texCacheHandles[idx] = texHandle;
            this.dx12_texCacheSlots[idx] = slot;
        }
        return slot;
    }

    @Unique
    private void dx12_pushSegment(byte kind, int start, int countOrEnd) {
        int idx = this.dx12_segTotal;
        if (idx >= this.dx12_segKind.length) {
            int newCap = this.dx12_segKind.length << 1;
            this.dx12_segKind = Arrays.copyOf(this.dx12_segKind, newCap);
            this.dx12_segStart = Arrays.copyOf(this.dx12_segStart, newCap);
            this.dx12_segCount = Arrays.copyOf(this.dx12_segCount, newCap);
        }
        this.dx12_segKind[idx] = kind;
        this.dx12_segStart[idx] = start;
        this.dx12_segCount[idx] = countOrEnd;
        this.dx12_segTotal = idx + 1;
    }

    @Unique
    private void dx12_resetFrameState() {
        this.dx12_segTotal = 0;
        this.dx12_segAfterBlurStart = 0;
        this.dx12_gpuQuadTotal = 0;
        this.dx12_captureActive = false;
        this.dx12_hudTextAllowed = false;
        this.dx12_mgr = null;
        this.dx12_inBeforeBlur = true;
        this.dx12_openGpuSeg = false;
        this.dx12_openVanillaSeg = false;
        this.dx12_vanillaDrawsBefore = 0;
        Arrays.fill(this.dx12_texCacheHandles, 0L);
        Arrays.fill(this.dx12_texCacheSlots, -1);
    }

    @Unique
    private static void dx12_logOnce(String context, Throwable t) {
        if (!dx12_errorLogged) {
            dx12_errorLogged = true;
            System.err.println("[dx12-gpu-ui] " + context + ": " + t);
        }
    }

    @Unique
    private static final class GlyphCaptureConsumer implements VertexConsumer {
        final float[] vx = new float[4];
        final float[] vy = new float[4];
        final float[] vu = new float[4];
        final float[] vv = new float[4];
        final int[] vc = new int[4];
        int vertIdx;
        int curVert;
        boolean overflow;

        void reset() {
            this.vertIdx = 0;
            this.curVert = -1;
            this.overflow = false;
        }

        boolean isAxisAlignedQuad() {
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
}
