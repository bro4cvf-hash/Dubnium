package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.gui.GpuUiTextManager;
import com.xgdt.dx12.gui.mixinhelp.GpuUiFrameHelper;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GlyphRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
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

    @Shadow
    private void addElementToMesh(GuiElementRenderState element) {
        throw new AssertionError();
    }

    @Unique
    private final Consumer<GuiElementRenderState> dx12_elementConsumer = this::dx12_acceptElement;

    @Unique
    private static final Supplier<String> DX12_BEFORE_BLUR_LABEL = () -> "GUI before blur";

    @Unique
    private static final Supplier<String> DX12_AFTER_BLUR_LABEL = () -> "GUI after blur";

    @Unique
    private final GpuUiFrameHelper dx12_frame = new GpuUiFrameHelper();

    @Unique
    private boolean dx12_drawInterceptActive;
    @Unique
    private GpuUiTextManager dx12_drawMgr;
    @Unique
    private Dx12CommandEncoderBackend dx12_drawEncoder;
    @Unique
    private long dx12_drawCmdCtx;
    @Unique
    private long dx12_drawDepthHandle;
    @Unique
    private boolean dx12_drawHasDepth;
    @Unique
    private boolean dx12_hasBeforeBlur;
    @Unique
    private boolean dx12_hasAfterBlur;

    @Inject(method = "prepare", at = @At("HEAD"))
    private void dx12_gpuUiPrepareHead(CallbackInfo ci) {
        this.dx12_frame.onPrepareHead();
    }

    @Inject(method = "addElementsToMeshes", at = @At("HEAD"))
    private void dx12_gpuUiRangeHead(GuiRenderState.TraverseRange range, CallbackInfo ci) {
        this.dx12_frame.onRangeHead(range);
    }

    @Redirect(
            method = "addElementsToMeshes",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;forEachElement(Ljava/util/function/Consumer;Lnet/minecraft/client/renderer/state/gui/GuiRenderState$TraverseRange;)V"
            )
    )
    private void dx12_gpuUiForEachElement(
            GuiRenderState renderState,
            Consumer<GuiElementRenderState> consumer,
            GuiRenderState.TraverseRange range) {
        renderState.forEachElement(this.dx12_elementConsumer, range);
    }

    @Unique
    private void dx12_acceptElement(GuiElementRenderState element) {
        int action = this.dx12_frame.onAddElementHead(element, this.draws.size());
        if (action == 1) {
            return;
        }
        if (action == 2) {
            this.previousDraw = null;
        }
        this.addElementToMesh(element);
        this.dx12_frame.onAddElementReturn(this.draws.size());
    }

    @Inject(method = "draw", at = @At("HEAD"))
    private void dx12_gpuUiDrawHead(CallbackInfo ci) {
        this.dx12_drawInterceptActive = false;
        this.dx12_drawMgr = null;
        this.dx12_drawEncoder = null;
        this.dx12_drawCmdCtx = 0L;
        this.dx12_drawDepthHandle = 0L;
        this.dx12_drawHasDepth = false;
        this.dx12_hasBeforeBlur = false;
        this.dx12_hasAfterBlur = false;
        if (!this.dx12_frame.canInterceptDraw()) {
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
            GpuBufferSlice dynamicTransforms = this.dx12_frame.setupDrawState(
                    this.guiProjection, this.guiProjectionMatrixBuffer,
                    target, colorTex, encoder, mgr, mc);
            if (dynamicTransforms == null) {
                this.dx12_frame.finishDraw(mgr);
                return;
            }
            long depthHandle = (target.hasDepth() && target.getDepthTexture() instanceof Dx12GpuTexture dt)
                    ? dt.handle()
                    : 0L;
            this.dx12_drawMgr = mgr;
            this.dx12_drawEncoder = encoder;
            this.dx12_drawCmdCtx = encoder.dx12NativeHandle();
            this.dx12_drawDepthHandle = depthHandle;
            this.dx12_drawHasDepth = depthHandle != 0L;
            int afterStart = this.dx12_frame.segAfterBlurStart();
            this.dx12_hasBeforeBlur = afterStart > 0;
            this.dx12_hasAfterBlur = afterStart < this.dx12_frame.segTotal();
            this.dx12_drawInterceptActive = true;
        } catch (Throwable t) {
            GpuUiFrameHelper.logOnce("draw setup error", t);
            this.dx12_frame.finishDraw(mgr);
        }
    }

    @Redirect(
            method = "draw",
            at = @At(value = "INVOKE", target = "Ljava/util/List;isEmpty()Z")
    )
    private boolean dx12_gpuUiDrawsIsEmpty(List<?> list) {
        return !this.dx12_drawInterceptActive && list.isEmpty();
    }

    @Redirect(
            method = "draw",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/gui/render/GuiRenderer;firstDrawIndexAfterBlur:I",
                    ordinal = 0
            )
    )
    private int dx12_gpuUiBeforeBlurGate(GuiRenderer self) {
        if (this.dx12_drawInterceptActive && this.dx12_hasBeforeBlur) {
            return Math.max(1, this.firstDrawIndexAfterBlur);
        }
        return this.firstDrawIndexAfterBlur;
    }

    @Redirect(
            method = "draw",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/gui/render/GuiRenderer;firstDrawIndexAfterBlur:I",
                    ordinal = 2
            )
    )
    private int dx12_gpuUiAfterBlurGate(GuiRenderer self) {
        if (this.dx12_drawInterceptActive) {
            return this.dx12_hasAfterBlur ? -1 : Integer.MAX_VALUE;
        }
        return this.firstDrawIndexAfterBlur;
    }

    @Redirect(
            method = "draw",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/render/GuiRenderer;executeDrawRange(Ljava/util/function/Supplier;Lcom/mojang/blaze3d/pipeline/RenderTarget;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;II)V",
                    ordinal = 0
            )
    )
    private void dx12_gpuUiExecuteBeforeBlur(
            GuiRenderer self, Supplier<String> name, RenderTarget target,
            GpuBufferSlice dynamicTransforms, int start, int end) {
        if (!this.dx12_drawInterceptActive) {
            this.executeDrawRange(name, target, dynamicTransforms, start, end);
            return;
        }
        try {
            dx12_replaySegments(0, this.dx12_frame.segAfterBlurStart(), DX12_BEFORE_BLUR_LABEL,
                    target, dynamicTransforms, this.dx12_drawEncoder, this.dx12_drawCmdCtx,
                    this.dx12_drawMgr, this.dx12_drawDepthHandle, this.dx12_drawHasDepth);
        } catch (Throwable t) {
            GpuUiFrameHelper.logOnce("draw before-blur replay error", t);
        }
    }

    @Redirect(
            method = "draw",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/render/GuiRenderer;executeDrawRange(Ljava/util/function/Supplier;Lcom/mojang/blaze3d/pipeline/RenderTarget;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;II)V",
                    ordinal = 1
            )
    )
    private void dx12_gpuUiExecuteAfterBlur(
            GuiRenderer self, Supplier<String> name, RenderTarget target,
            GpuBufferSlice dynamicTransforms, int start, int end) {
        if (!this.dx12_drawInterceptActive) {
            this.executeDrawRange(name, target, dynamicTransforms, start, end);
            return;
        }
        try {
            dx12_replaySegments(this.dx12_frame.segAfterBlurStart(), this.dx12_frame.segTotal(),
                    DX12_AFTER_BLUR_LABEL, target, dynamicTransforms, this.dx12_drawEncoder,
                    this.dx12_drawCmdCtx, this.dx12_drawMgr, this.dx12_drawDepthHandle, this.dx12_drawHasDepth);
        } catch (Throwable t) {
            GpuUiFrameHelper.logOnce("draw after-blur replay error", t);
        }
    }

    @Inject(method = "draw", at = @At("RETURN"))
    private void dx12_gpuUiDrawReturn(CallbackInfo ci) {
        if (this.dx12_drawInterceptActive) {
            GpuUiTextManager mgr = this.dx12_drawMgr;
            this.dx12_drawInterceptActive = false;
            this.dx12_drawMgr = null;
            this.dx12_drawEncoder = null;
            if (mgr != null) {
                this.dx12_frame.finishDraw(mgr);
            }
        }
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void dx12_gpuUiRenderReturn(CallbackInfo ci) {
        this.dx12_frame.onRenderReturn();
    }

    @Unique
    private void dx12_replaySegments(
            int segBegin, int segEnd, Supplier<String> label,
            RenderTarget target, GpuBufferSlice dynamicTransforms,
            Dx12CommandEncoderBackend encoder, long cmdCtx,
            GpuUiTextManager mgr, long depthHandle, boolean hasDepth) {
        for (int i = segBegin; i < segEnd; i++) {
            if (this.dx12_frame.segKind(i) == GpuUiFrameHelper.SEG_GPU) {
                this.dx12_frame.flushGpuSegment(
                        i, segEnd, target, encoder, cmdCtx, mgr, depthHandle, hasDepth);
            } else {
                int drawStart = this.dx12_frame.segStart(i);
                int drawEnd = this.dx12_frame.segCount(i);
                if (drawEnd > drawStart) {
                    this.executeDrawRange(label, target, dynamicTransforms, drawStart, drawEnd);
                }
            }
        }
    }
}
