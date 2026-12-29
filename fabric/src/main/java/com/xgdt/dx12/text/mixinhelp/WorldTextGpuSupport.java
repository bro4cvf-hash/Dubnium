package com.xgdt.dx12.text.mixinhelp;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.xgdt.dx12.dx12.ActiveLevelProjection;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import com.xgdt.dx12.entity.GpuEntityConfig;
import com.xgdt.dx12.gui.GpuUiTextConfig;
import com.xgdt.dx12.gui.GpuUiTextManager;
import java.util.function.Function;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Shared frame lifecycle, flush, logging, and fallback helpers for 3D world text
 * ({@code TextFeatureRendererGpuMixin}, its inner mixins, and {@code NameTagFeatureRendererGpuMixin}).
 */
public final class WorldTextGpuSupport {
    private static final Matrix4f VIEW_PROJ = new Matrix4f();

    private static boolean beginErrorLogged;
    private static boolean flushErrorLogged;
    private static boolean nameTagErrorLogged;
    private static boolean nameTagFullWarnLogged;
    private static boolean textErrorLogged;
    private static boolean textFullWarnLogged;

    private WorldTextGpuSupport() {}

    public static GpuUiTextManager tryGetActiveNameTagManager() {
        try {
            if (GpuEntityConfig.isOffscreenOrGuiPass()) {
                return null;
            }
            GpuUiTextManager mgr = GpuUiTextManager.getInstance();
            if (Dx12Device.sharedEncoder() == null || !mgr.ensureInitialized() || !mgr.isInFrame()) {
                return null;
            }
            return mgr;
        } catch (Throwable t) {
            logNameTagError("NameTagFeatureRenderer init error: " + t);
            return null;
        }
    }

    public static GpuUiTextManager tryGetActiveTextManager() {
        try {
            if (GpuEntityConfig.isOffscreenOrGuiPass()) {
                return null;
            }
            GpuUiTextManager mgr = GpuUiTextManager.getInstance();
            if (Dx12Device.sharedEncoder() == null || !mgr.ensureInitialized() || !mgr.isInFrame()) {
                return null;
            }
            return mgr;
        } catch (Throwable t) {
            logTextError("TextFeatureRenderer init error: " + t);
            return null;
        }
    }

    public static void logNameTagError(String message) {
        if (!nameTagErrorLogged) {
            nameTagErrorLogged = true;
            System.err.println("[dx12-gpu-text] " + message);
        }
    }

    public static void logNameTagBufferFull() {
        if (!nameTagFullWarnLogged) {
            nameTagFullWarnLogged = true;
            System.err.println("[dx12-gpu-text] World text buffer full; dropping excess name tag quads");
        }
    }

    public static void logTextError(String message) {
        if (!textErrorLogged) {
            textErrorLogged = true;
            System.err.println("[dx12-gpu-text] " + message);
        }
    }

    public static void logTextBufferFull() {
        if (!textFullWarnLogged) {
            textFullWarnLogged = true;
            System.err.println("[dx12-gpu-text] World text buffer full; dropping excess quads");
        }
    }

    /**
     * Ensures {@link GpuUiTextManager} has an active frame before world text groups are built.
     */
    public static void beginFrameIfNeeded() {
        try {
            if (!GpuUiTextConfig.shouldUseGpuWorldText() || GpuEntityConfig.isOffscreenOrGuiPass()) {
                return;
            }
            GpuUiTextManager mgr = GpuUiTextManager.getInstance();
            if (mgr.ensureInitialized() && !mgr.isInFrame()) {
                mgr.beginFrame();
            }
        } catch (Throwable t) {
            if (!beginErrorLogged) {
                beginErrorLogged = true;
                System.err.println("[dx12-gpu-text] prepareFrame beginFrame error: " + t);
            }
        }
    }

    /**
     * Flushes captured 3D world text (signs, name tags, display text) at the end of
     * {@code PreparedFrame#executeTranslucent()} inside a LOAD render pass.
     */
    public static void flushWorldText(FeatureFrameContext context) {
        try {
            if (!GpuUiTextConfig.shouldUseGpuWorldText() || GpuEntityConfig.isOffscreenOrGuiPass()) {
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
            long lightmapHandle = getLightmapHandle(context, mc);
            if (lightmapHandle == 0L) {
                return;
            }

            ActiveLevelProjection.computeViewProj(camera, VIEW_PROJ);
            long depthHandle = (rt.getDepthTexture() instanceof Dx12GpuTexture depthTex)
                    ? depthTex.handle()
                    : 0L;
            boolean hasDepth = depthHandle != 0L;
            boolean flipY = false;

            // setFrameUniforms only writes to the mapped UPLOAD CBV ring (no barriers/copies),
            // so we can stay inside the open sticky render pass.
            if (!mgr.prepareDraw(cmdCtx, VIEW_PROJ, rt.width, rt.height, flipY)) {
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
            if (!flushErrorLogged) {
                flushErrorLogged = true;
                System.err.println("[dx12-gpu-text] executeTranslucent flush error: " + t);
            }
        }
    }

    private static long getLightmapHandle(FeatureFrameContext context, Minecraft mc) {
        GpuTextureView view = (context != null)
                ? context.lightmap()
                : mc.gameRenderer.lightmap();
        if (view instanceof Dx12GpuTextureView dx12Lm) {
            return dx12Lm.handle();
        }
        return 0L;
    }

    /**
     * Reusable fallback visitor delegating to the caller's {@code getVertexBuilder} function.
     */
    public static final class FallbackVisitor implements Font.GlyphVisitor {
        private final Matrix4f pose = new Matrix4f();
        private int lightCoords = 15728880;
        private Font.DisplayMode displayMode = Font.DisplayMode.NORMAL;
        private Function<RenderType, VertexConsumer> builderFn;

        public void prepare(
                Matrix4fc pose,
                int lightCoords,
                Font.DisplayMode displayMode,
                Function<RenderType, VertexConsumer> builderFn) {
            this.pose.set(pose);
            this.lightCoords = lightCoords;
            this.displayMode = displayMode;
            this.builderFn = builderFn;
        }

        @Override
        public void acceptRenderable(TextRenderable renderable) {
            VertexConsumer vc = this.builderFn.apply(renderable.renderType(this.displayMode));
            renderable.render(this.pose, vc, this.lightCoords, false);
        }
    }
}
