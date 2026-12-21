package com.xgdt.dx12.mixin;

import com.xgdt.dx12.gui.GpuUiTextConfig;
import com.xgdt.dx12.gui.GpuUiTextManager;
import com.xgdt.dx12.text.mixinhelp.NameTagQuadCache;
import com.xgdt.dx12.text.mixinhelp.WorldTextGpuSupport;
import com.xgdt.dx12.text.mixinhelp.WorldTextQuadCaptureVisitor;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.NameTagFeatureRenderer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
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
    private static final Matrix4f DX12_IDENTITY_POSE = new Matrix4f();

    @Unique
    private final WorldTextQuadCaptureVisitor dx12_captureVisitor = new WorldTextQuadCaptureVisitor();

    @Unique
    private final WorldTextGpuSupport.FallbackVisitor dx12_fallbackVisitor =
            new WorldTextGpuSupport.FallbackVisitor();

    // 2-way set-associative local-space quad cache shared across NORMAL and SEE_THROUGH passes.
    // Pose, light, and seeThrough are always applied from the current Submit on every hit.
    @Unique
    private final NameTagQuadCache dx12_tagCache = new NameTagQuadCache();

    @Inject(method = "buildGroup", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_captureNameTags(
            FeatureFrameContext context,
            List<NameTagFeatureRenderer.Submit> submits,
            CallbackInfo ci) {
        if (!GpuUiTextConfig.shouldUseGpuWorldText() || submits == null || submits.isEmpty()) {
            return;
        }
        GpuUiTextManager mgr = WorldTextGpuSupport.tryGetActiveNameTagManager();
        if (mgr == null) {
            return;
        }

        Font font = context.font();
        int tick = this.dx12_tagCache.nextTickForFont(font);
        WorldTextQuadCaptureVisitor capture = this.dx12_captureVisitor;
        WorldTextGpuSupport.FallbackVisitor fallback = this.dx12_fallbackVisitor;

        for (int i = 0, n = submits.size(); i < n; i++) {
            NameTagFeatureRenderer.Submit submit = submits.get(i);
            Matrix4fc pose = submit.pose();
            int light = submit.lightCoords();
            Font.DisplayMode displayMode = submit.displayMode();
            boolean eligible = (displayMode == Font.DisplayMode.NORMAL
                    || displayMode == Font.DisplayMode.SEE_THROUGH);

            if (eligible && NameTagQuadCache.isAffinePose(pose)) {
                boolean seeThrough = (displayMode == Font.DisplayMode.SEE_THROUGH);
                Component text = submit.text();
                float x = submit.x();
                float y = submit.y();
                int color = submit.color();
                int bgColor = submit.backgroundColor();
                int xBits = x == 0.0f ? 0 : Float.floatToRawIntBits(x);
                int yBits = y == 0.0f ? 0 : Float.floatToRawIntBits(y);
                int hash = NameTagQuadCache.computeTagHash(text, xBits, yBits, color, bgColor);

                NameTagQuadCache.CachedTagQuads cached =
                        this.dx12_tagCache.lookup(hash, text, xBits, yBits, color, bgColor, tick);
                if (cached != null) {
                    if (cached.count > 0
                            && !NameTagQuadCache.flushCached(cached, pose, light, seeThrough, mgr)) {
                        WorldTextGpuSupport.logNameTagBufferFull();
                    }
                    continue;
                }

                FormattedCharSequence seq = text.getVisualOrderText();
                Font.PreparedText prepared = font.prepareText(seq, x, y, color, false, false, bgColor);
                capture.reset(DX12_IDENTITY_POSE, 0, seeThrough);
                try {
                    prepared.visit(capture);
                } catch (Throwable t) {
                    capture.markAborted();
                    WorldTextGpuSupport.logNameTagError("NameTagFeatureRenderer visit error: " + t);
                }
                if (!capture.isAborted()) {
                    if (capture.quadCount() > 0) {
                        if (!this.dx12_tagCache.hasObfuscation(seq)) {
                            this.dx12_tagCache.store(hash, text, xBits, yBits, color, bgColor, tick, capture.snapshotLocal());
                        }
                        if (!capture.flushTransformedToManager(pose, light, seeThrough, mgr)) {
                            WorldTextGpuSupport.logNameTagBufferFull();
                        }
                    }
                    continue;
                }

                fallback.prepare(pose, light, displayMode, this::getVertexBuilder);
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
                    capture.markAborted();
                    WorldTextGpuSupport.logNameTagError("NameTagFeatureRenderer visit error: " + t);
                }
                if (!capture.isAborted()) {
                    if (capture.quadCount() > 0 && !capture.flushToManager(mgr)) {
                        WorldTextGpuSupport.logNameTagBufferFull();
                    }
                    continue;
                }
            }

            fallback.prepare(pose, light, displayMode, this::getVertexBuilder);
            prepared.visit(fallback);
        }

        ci.cancel();
    }
}
