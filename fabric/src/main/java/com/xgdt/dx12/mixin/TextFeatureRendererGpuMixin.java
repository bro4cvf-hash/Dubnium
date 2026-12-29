package com.xgdt.dx12.mixin;

import com.xgdt.dx12.gui.GpuUiTextConfig;
import com.xgdt.dx12.gui.GpuUiTextManager;
import com.xgdt.dx12.text.mixinhelp.WorldTextGpuSupport;
import com.xgdt.dx12.text.mixinhelp.WorldTextQuadCaptureVisitor;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.feature.TextFeatureRenderer;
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
 * {@code POLYGON_OFFSET}, non-{@code Dx12GpuTextureView} font atlases, oversized submits,
 * or any capture failure. Leaves {@code SignTextCullingMixin} and
 * {@code FontPrepareCacheMixin} completely untouched.
 */
@Mixin(TextFeatureRenderer.class)
public abstract class TextFeatureRendererGpuMixin
        extends RenderTypeFeatureRenderer<TextFeatureRenderer.Submit> {

    @Unique
    private final WorldTextQuadCaptureVisitor dx12_captureVisitor = new WorldTextQuadCaptureVisitor();

    @Unique
    private final WorldTextGpuSupport.FallbackVisitor dx12_fallbackVisitor =
            new WorldTextGpuSupport.FallbackVisitor();

    @Inject(method = "buildGroup", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_captureWorldText(
            FeatureFrameContext context,
            List<TextFeatureRenderer.Submit> submits,
            CallbackInfo ci) {
        // MC 26.3 RenderPearl invokes executeTranslucent inside an active RenderPass, where
        // WorldTextGpuSupport.flushWorldText skips the GPU flush; never cancel buildGroup
        // while the GPU world-text path lacks a pre-pass split.
        if (Boolean.TRUE) {
            return;
        }
        if (!GpuUiTextConfig.shouldUseGpuWorldText() || submits == null || submits.isEmpty()) {
            return;
        }
        GpuUiTextManager mgr = WorldTextGpuSupport.tryGetActiveTextManager();
        if (mgr == null) {
            return;
        }

        for (int i = 0, n = submits.size(); i < n; i++) {
            if (!(submits.get(i).content() instanceof TextFeatureRenderer.Content.Text)) {
                return;
            }
        }

        Font font = context.font();
        WorldTextQuadCaptureVisitor capture = this.dx12_captureVisitor;
        WorldTextGpuSupport.FallbackVisitor fallback = this.dx12_fallbackVisitor;

        for (int i = 0, n = submits.size(); i < n; i++) {
            TextFeatureRenderer.Submit submit = submits.get(i);
            TextFeatureRenderer.Content.Text text = (TextFeatureRenderer.Content.Text) submit.content();
            Matrix4fc pose = submit.pose();
            int light = submit.lightCoords();
            Font.DisplayMode displayMode = submit.displayMode();

            if (text.outlineColor() != 0) {
                // Outlined 8x text uses POLYGON_OFFSET; render via vanilla path.
                Font.PreparedText outline = font.prepare8xTextOutline(
                        text.string(), text.x(), text.y(), text.outlineColor());
                Font.PreparedText inner = font.prepareText(
                        text.string(), text.x(), text.y(), text.color(), false, false, 0);
                fallback.prepare(pose, light, Font.DisplayMode.NORMAL, this::getVertexBuilder);
                outline.visit(fallback);
                fallback.prepare(pose, light, Font.DisplayMode.POLYGON_OFFSET, this::getVertexBuilder);
                inner.visit(fallback);
                continue;
            }

            Font.PreparedText prepared = font.prepareText(
                    text.string(),
                    text.x(),
                    text.y(),
                    text.color(),
                    text.dropShadow(),
                    false,
                    text.backgroundColor());

            boolean eligible = (displayMode == Font.DisplayMode.NORMAL
                    || displayMode == Font.DisplayMode.SEE_THROUGH);
            if (eligible) {
                boolean seeThrough = (displayMode == Font.DisplayMode.SEE_THROUGH);
                capture.reset(pose, light, seeThrough);
                try {
                    prepared.visit(capture);
                } catch (Throwable t) {
                    capture.markAborted();
                    WorldTextGpuSupport.logTextError("TextFeatureRenderer visit error: " + t);
                }
                if (!capture.isAborted()) {
                    if (capture.quadCount() > 0 && !capture.flushToManager(mgr)) {
                        WorldTextGpuSupport.logTextBufferFull();
                    }
                    continue;
                }
            }

            fallback.prepare(pose, light, displayMode, this::getVertexBuilder);
            prepared.visit(fallback);
        }

        ci.cancel();
    }

    /**
     * Ensures {@link GpuUiTextManager} has an active frame before world text groups are built.
     */
    @Mixin(FeatureRenderDispatcher.class)
    public abstract static class DispatcherMixin {

        @Inject(method = "prepareFrame", at = @At("HEAD"), remap = false)
        private void dx12_gpuWorldTextBeginFrame(
                SubmitNodeStorage submitNodeStorage,
                CallbackInfoReturnable<FeatureRenderDispatcher.PreparedFrame> cir) {
            WorldTextGpuSupport.beginFrameIfNeeded();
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

        @Inject(method = "executeTranslucent", at = @At("RETURN"), remap = false)
        private void dx12_flushWorldText(CallbackInfo ci) {
            WorldTextGpuSupport.flushWorldText(this.context);
        }
    }
}
