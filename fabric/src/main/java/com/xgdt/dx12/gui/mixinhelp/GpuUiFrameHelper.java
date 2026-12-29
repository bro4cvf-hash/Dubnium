package com.xgdt.dx12.gui.mixinhelp;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.gui.GpuUiTextConfig;
import com.xgdt.dx12.gui.GpuUiTextManager;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.joml.Matrix4f;

/**
 * Per-frame ordered segment recorder and native replay helper for GPU-driven 2D UI quads.
 * Extracted out of {@code GuiRendererGpuUiMixin} to stay outside {@code com.xgdt.dx12.mixin.*}.
 */
public final class GpuUiFrameHelper {

    public static final byte SEG_GPU = 0;
    public static final byte SEG_VANILLA = 1;

    private static final int SEG_INIT_CAP = 64;
    private static boolean errorLogged;

    // Reusable per-frame ordered segment arrays (zero per-frame allocations)
    private byte[] segKind = new byte[SEG_INIT_CAP];
    private int[] segStart = new int[SEG_INIT_CAP];
    private int[] segCount = new int[SEG_INIT_CAP];
    private int segTotal = 0;
    private int segAfterBlurStart = 0;
    private int gpuQuadTotal = 0;

    private boolean captureActive = false;
    private boolean hudTextAllowed = false;
    private GpuUiTextManager mgr;
    private boolean openGpuSeg = false;
    private boolean openVanillaSeg = false;
    private int vanillaDrawsBefore = 0;
    private int rtWidth = 0;
    private int rtHeight = 0;
    private float scaleX = 1.0f;
    private float scaleY = 1.0f;

    private final Matrix4f tmpTransform = new Matrix4f();
    private final long[] colorTex = new long[1];
    private final int[] colorMips = new int[1];
    private final byte[] clearFlags = new byte[1];
    private final float[] clearColors = new float[4];
    private final GpuUiCaptureHelper captureHelper = new GpuUiCaptureHelper();

    public void onPrepareHead() {
        resetFrameState();
        this.captureActive = false;
        try {
            if (!GpuUiTextConfig.shouldUseGpuHud()) {
                return;
            }
            if (Dx12Device.sharedEncoder() == null) {
                return;
            }
            GpuUiTextManager manager = GpuUiTextManager.getInstance();
            if (!manager.ensureInitialized()) {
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
            this.rtWidth = rt.width;
            this.rtHeight = rt.height;
            this.scaleX = (float) rt.width / guiW;
            this.scaleY = (float) rt.height / guiH;
            this.mgr = manager;
            this.hudTextAllowed = GpuUiTextConfig.shouldUseGpuHudText();
            manager.clearUiQuadsOnly();
            this.captureActive = true;
        } catch (Throwable t) {
            logOnce("prepare init error", t);
            this.captureActive = false;
        }
    }

    public void onRangeHead(GuiRenderState.TraverseRange range) {
        this.openGpuSeg = false;
        this.openVanillaSeg = false;
        this.vanillaDrawsBefore = 0;
        if (range == GuiRenderState.TraverseRange.BEFORE_BLUR) {
            this.segTotal = 0;
            this.segAfterBlurStart = 0;
            this.gpuQuadTotal = 0;
        } else {
            this.segAfterBlurStart = this.segTotal;
        }
    }

    /**
     * @return {@code 0} = vanilla fallback, {@code 1} = cancel vanilla,
     *         {@code 2} = vanilla fallback and caller must clear {@code previousDraw = null}.
     */
    public int onAddElementHead(GuiElementRenderState element, int currentDrawCount) {
        if (!this.captureActive || element == null) {
            return 0;
        }
        try {
            GpuUiTextManager manager = this.mgr != null ? this.mgr : GpuUiTextManager.getInstance();
            int captureResult = this.captureHelper.tryCaptureElement(
                    element, manager, this.rtWidth, this.rtHeight,
                    this.scaleX, this.scaleY, this.hudTextAllowed);
            if (captureResult == 1) {
                // Captured as a GPU quad
                int quadIdxAfter = manager.getUiQuadCount();
                if (!this.openGpuSeg) {
                    this.openVanillaSeg = false;
                    pushSegment(SEG_GPU, quadIdxAfter - 1, 1);
                    this.openGpuSeg = true;
                } else {
                    this.segCount[this.segTotal - 1]++;
                }
                this.gpuQuadTotal++;
                return 1;
            } else if (captureResult == 2) {
                // Fully clipped out by empty scissor; safe to skip
                return 1;
            }
        } catch (Throwable t) {
            logOnce("capture element error", t);
        }

        // Vanilla fallback: break previousDraw batching if a GPU segment just ended
        // so the vanilla Draw starts strictly AFTER the GPU segment.
        this.vanillaDrawsBefore = currentDrawCount;
        if (this.openGpuSeg) {
            this.openGpuSeg = false;
            return 2;
        }
        return 0;
    }

    public void onAddElementReturn(int drawCount) {
        if (!this.captureActive) {
            return;
        }
        if (drawCount <= this.vanillaDrawsBefore) {
            return;
        }
        if (!this.openVanillaSeg) {
            pushSegment(SEG_VANILLA, this.vanillaDrawsBefore, drawCount);
            this.openVanillaSeg = true;
        } else {
            // For vanilla segments, segStart=firstDrawIdx, segCount=exclusiveEndDrawIdx
            this.segCount[this.segTotal - 1] = drawCount;
        }
    }

    public boolean canInterceptDraw() {
        return this.captureActive && this.gpuQuadTotal > 0;
    }

    public GpuBufferSlice setupDrawState(
            Projection guiProjection,
            ProjectionMatrixBuffer guiProjectionMatrixBuffer,
            RenderTarget target,
            Dx12GpuTexture colorTex,
            Dx12CommandEncoderBackend encoder,
            GpuUiTextManager manager,
            Minecraft mc) {
        WindowRenderState window = mc.gameRenderer.gameRenderState().windowRenderState;
        guiProjection.setupOrtho(
                1000.0f,
                11000.0f,
                (float) window.width / (float) window.guiScale,
                (float) window.height / (float) window.guiScale,
                true);
        RenderSystem.setProjectionMatrix(
                guiProjectionMatrixBuffer.getBuffer(guiProjection),
                ProjectionType.ORTHOGRAPHIC);
        GpuBufferSlice dynamicTransforms = RenderSystem.getDynamicUniforms()
                .writeTransform(this.tmpTransform.identity().setTranslation(0.0f, 0.0f, -11000.0f));

        encoder.dx12EnsureListOpen();
        long cmdCtx = encoder.dx12NativeHandle();
        if (cmdCtx == 0L) {
            logOnce("dx12NativeHandle() returned 0 in draw()", new IllegalStateException("null cmdCtx"));
            return null;
        }
        manager.ensureNativeFrameStarted();
        if (!manager.prepareHud(cmdCtx, target.width, target.height)) {
            logOnce("prepareHud returned false", new IllegalStateException("prepareHud failed"));
            return null;
        }
        this.colorTex[0] = colorTex.handle();
        return dynamicTransforms;
    }

    public void flushGpuSegment(
            int segIndex, int segEnd,
            RenderTarget target, Dx12CommandEncoderBackend encoder,
            long cmdCtx, GpuUiTextManager manager,
            long depthHandle, boolean hasDepth) {
        int quadStart = this.segStart[segIndex];
        int quadCount = this.segCount[segIndex];
        if (quadCount <= 0) {
            return;
        }
        encoder.dx12EnsureListOpen();
        boolean passStarted = false;
        try {
            Dx12Native.dx12BeginRenderPass(
                    cmdCtx, this.colorTex, this.colorMips,
                    this.clearFlags, this.clearColors,
                    depthHandle, 0, (byte) 0, 0.0,
                    0, 0, target.width, target.height);
            passStarted = true;
            if (!manager.flushUiQuadRange(cmdCtx, quadStart, quadCount, target.width, target.height, hasDepth)
                    && !errorLogged) {
                logOnce("flushUiQuadRange returned false (start=" + quadStart
                        + " count=" + quadCount + " seg=" + segIndex + "/" + segEnd + ")",
                        new IllegalStateException("renderUiQuads failed"));
            }
        } finally {
            if (passStarted) {
                Dx12Native.dx12EndRenderPass(cmdCtx);
                encoder.dx12InvalidatePipelineCache();
            }
        }
    }

    public void finishDraw(GpuUiTextManager manager) {
        manager.clearUiQuadsOnly();
        manager.endHudFrame();
        resetFrameState();
    }

    public void onRenderReturn() {
        GpuUiTextManager manager = GpuUiTextManager.getInstance();
        if (this.gpuQuadTotal > 0 || this.captureActive) {
            manager.clearUiQuadsOnly();
            resetFrameState();
        }
        // Always close the combined world-text + HUD frame so skipped/early-return draws
        // cannot leave inFrame=true and stall native frameSlot rotation across frames.
        if (manager.isInFrame()) {
            manager.endHudFrame();
        }
    }

    public int segTotal() {
        return this.segTotal;
    }

    public int segAfterBlurStart() {
        return this.segAfterBlurStart;
    }

    public byte segKind(int index) {
        return this.segKind[index];
    }

    public int segStart(int index) {
        return this.segStart[index];
    }

    public int segCount(int index) {
        return this.segCount[index];
    }

    private void pushSegment(byte kind, int start, int countOrEnd) {
        int idx = this.segTotal;
        if (idx >= this.segKind.length) {
            int newCap = this.segKind.length << 1;
            this.segKind = Arrays.copyOf(this.segKind, newCap);
            this.segStart = Arrays.copyOf(this.segStart, newCap);
            this.segCount = Arrays.copyOf(this.segCount, newCap);
        }
        this.segKind[idx] = kind;
        this.segStart[idx] = start;
        this.segCount[idx] = countOrEnd;
        this.segTotal = idx + 1;
    }

    private void resetFrameState() {
        this.segTotal = 0;
        this.segAfterBlurStart = 0;
        this.gpuQuadTotal = 0;
        this.captureActive = false;
        this.hudTextAllowed = false;
        this.mgr = null;
        this.openGpuSeg = false;
        this.openVanillaSeg = false;
        this.vanillaDrawsBefore = 0;
        this.captureHelper.resetTexCache();
    }

    public static void logOnce(String context, Throwable t) {
        if (!errorLogged) {
            errorLogged = true;
            System.err.println("[dx12-gpu-ui] " + context + ": " + t);
        }
    }
}
