package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.ActiveLevelProjection;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import com.xgdt.dx12.entity.GpuEntityConfig;
import com.xgdt.dx12.item.GpuItemConfig;
import com.xgdt.dx12.item.GpuItemManager;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.world.item.ItemDisplayContext;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hooks MC 26.2 {@link ItemFeatureRenderer} to capture dropped items, held items,
 * and items inside item frames into {@link GpuItemManager} for GPU-driven instanced
 * rendering.
 *
 * <p>GUI, outlined, and first-person hand items bypass this hook so {@code GuiItemAtlas},
 * outline, and {@code renderItemInHand} ({@code hudProjection}) match vanilla.
 */
@Mixin(ItemFeatureRenderer.class)
public abstract class ItemFeatureRendererGpuMixin {

    @Unique
    private TextureManager dx12_textureManager;

    @Unique
    private GpuTextureView dx12_lightmap;

    @Unique
    private final Set<ItemFeatureRenderer.Submit> dx12_capturedSubmits =
            Collections.newSetFromMap(new IdentityHashMap<>());

    @Unique
    private static boolean dx12_captureErrorLogged;

    @Inject(method = "buildGroup", at = @At("HEAD"), remap = false)
    private void dx12_captureFrameContext(
            FeatureFrameContext context,
            List<ItemFeatureRenderer.Submit> submits,
            CallbackInfo ci) {
        this.dx12_textureManager = (context != null) ? context.textureManager() : null;
        this.dx12_lightmap = (context != null) ? context.lightmap() : null;
        this.dx12_capturedSubmits.clear();
    }

    @Inject(method = "buildGroup", at = @At("RETURN"), remap = false)
    private void dx12_releaseFrameContext(
            FeatureFrameContext context,
            List<ItemFeatureRenderer.Submit> submits,
            CallbackInfo ci) {
        this.dx12_textureManager = null;
        this.dx12_lightmap = null;
        this.dx12_capturedSubmits.clear();
    }

    @Inject(method = "prepareSubmit", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_tryCaptureItemSubmit(
            ItemFeatureRenderer.Submit submit,
            CallbackInfo ci) {
        try {
            // MC 26.3 RenderPearl invokes executeSolid/executeTranslucent inside an active
            // RenderPass, where dx12HasActiveRenderPass() skips the GPU flush; never cancel
            // prepareSubmit here or captured items are swallowed.
            if (Boolean.TRUE) {
                return;
            }
            if (!GpuItemConfig.shouldUseGpuItems() || GpuEntityConfig.isInHandPass()
                    || GpuEntityConfig.isOffscreenOrGuiPass()
                    || submit.outlineColor() != 0 || submit.quads().isEmpty()
                    || submit.displayContext() == ItemDisplayContext.GUI
                    || submit.displayContext().firstPerson()) {
                return;
            }
            if (this.dx12_textureManager == null) return;
            GpuItemManager mgr = GpuItemManager.getInstance();
            if (!mgr.isInFrame() || Dx12Device.sharedEncoder() == null || !mgr.ensureInitialized()) {
                return;
            }
            boolean captured = mgr.tryCaptureSubmit(
                    submit.pose().pose(),
                    submit.quads(),
                    submit.tintLayers(),
                    submit.lightCoords(),
                    submit.overlayCoords(),
                    submit.foilType());
            if (captured) {
                this.dx12_capturedSubmits.add(submit);
                ci.cancel();
            }
        } catch (Throwable t) {
            if (!dx12_captureErrorLogged) {
                dx12_captureErrorLogged = true;
                System.err.println("[dx12-gpu-item] prepareSubmit capture error: " + t);
            }
        }
    }

    /**
     * Resets per-frame GPU item buffers at the start of {@link FeatureRenderDispatcher#prepareFrame}
     * (before {@link ItemFeatureRenderer#buildGroup} runs).
     */
    @Mixin(FeatureRenderDispatcher.class)
    public abstract static class DispatcherMixin {

        @Unique
        private static boolean dx12_beginErrorLogged;

        @Inject(method = "prepareFrame", at = @At("HEAD"), remap = false)
        private void dx12_gpuItemsBeginFrame(
                SubmitNodeStorage submitNodeStorage,
                CallbackInfoReturnable<FeatureRenderDispatcher.PreparedFrame> cir) {
            try {
                if (!GpuItemConfig.shouldUseGpuItems() || GpuEntityConfig.isOffscreenOrGuiPass()) {
                    return;
                }
                GpuItemManager mgr = GpuItemManager.getInstance();
                if (mgr.ensureInitialized()) {
                    mgr.beginFrame();
                }
            } catch (Throwable t) {
                if (!dx12_beginErrorLogged) {
                    dx12_beginErrorLogged = true;
                    System.err.println("[dx12-gpu-item] prepareFrame beginFrame error: " + t);
                }
            }
        }
    }

    /**
     * Flushes captured GPU items at the end of {@code executeSolid} ({@code SOLID}/{@code CUTOUT})
     * and {@code executeTranslucent} ({@code TRANSLUCENT}/{@code GLINT}) inside LOAD render passes.
     */
    @Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
    public abstract static class PreparedFrameMixin {

        @Shadow
        private FeatureFrameContext context;

        @Unique
        private static final Matrix4f DX12_VIEW_PROJ = new Matrix4f();

        @Unique
        private static boolean dx12_solidErrorLogged;

        @Unique
        private static boolean dx12_translucentErrorLogged;

        @Inject(method = "executeSolid", at = @At("RETURN"), remap = false)
        private void dx12_gpuItemsFlushSolid(CallbackInfo ci) {
            try {
                if (!GpuItemConfig.shouldUseGpuItems() || GpuEntityConfig.isOffscreenOrGuiPass()) {
                    return;
                }
                GpuItemManager mgr = GpuItemManager.getInstance();
                boolean hasSolid = mgr.getSolidCount() > 0;
                boolean hasCutout = mgr.getCutoutCount() > 0;
                if (!hasSolid && !hasCutout) {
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
                TextureManager texMgr = (this.context != null)
                        ? this.context.textureManager()
                        : mc.getTextureManager();
                long lightmapHandle = dx12_getLightmapHandle(mc);
                if (texMgr == null || lightmapHandle == 0L) {
                    return;
                }

                ActiveLevelProjection.computeViewProj(camera, DX12_VIEW_PROJ);
                long depthHandle = (rt.getDepthTexture() instanceof Dx12GpuTexture depthTex)
                        ? depthTex.handle()
                        : 0L;
                boolean hasDepth = depthHandle != 0L;
                boolean flipY = false;

                // Only break the open sticky pass if new item mesh uploads require COPY_DEST barriers.
                // setFrameUniforms writes to the mapped UPLOAD ring and is safe inside a render pass.
                if (mgr.hasPendingUploads()) { Dx12StickyPass.flushIfOpen(encoder); }
                if (!mgr.prepareDraw(cmdCtx, DX12_VIEW_PROJ, flipY)) {
                    return;
                }

                if (Dx12StickyPass.ensure(encoder, colorTex.handle(), depthHandle, rt.width, rt.height)) {
                    try {
                        if (hasSolid) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuItemManager.PASS_SOLID, texMgr,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                        if (hasCutout) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuItemManager.PASS_CUTOUT, texMgr,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                    } catch (Throwable t) {
                        Dx12StickyPass.flushIfOpen(encoder);
                        throw t;
                    }
                }
            } catch (Throwable t) {
                if (!dx12_solidErrorLogged) {
                    dx12_solidErrorLogged = true;
                    System.err.println("[dx12-gpu-item] executeSolid flush error: " + t);
                }
            }
        }

        @Inject(method = "executeTranslucent", at = @At("RETURN"), remap = false)
        private void dx12_gpuItemsFlushTranslucent(CallbackInfo ci) {
            try {
                if (!GpuItemConfig.shouldUseGpuItems() || GpuEntityConfig.isOffscreenOrGuiPass()) {
                    return;
                }
                GpuItemManager mgr = GpuItemManager.getInstance();
                boolean hasTranslucent = mgr.getTranslucentCount() > 0;
                boolean hasGlint = mgr.getGlintCount() > 0;
                if (!hasTranslucent && !hasGlint) {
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
                TextureManager texMgr = (this.context != null)
                        ? this.context.textureManager()
                        : mc.getTextureManager();
                long lightmapHandle = dx12_getLightmapHandle(mc);
                if (texMgr == null || lightmapHandle == 0L) {
                    return;
                }

                ActiveLevelProjection.computeViewProj(camera, DX12_VIEW_PROJ);
                long depthHandle = (rt.getDepthTexture() instanceof Dx12GpuTexture depthTex)
                        ? depthTex.handle()
                        : 0L;
                boolean hasDepth = depthHandle != 0L;
                boolean flipY = false;

                // Only break the open sticky pass if new item mesh uploads require COPY_DEST barriers.
                // setFrameUniforms writes to the mapped UPLOAD ring and is safe inside a render pass.
                if (mgr.hasPendingUploads()) { Dx12StickyPass.flushIfOpen(encoder); }
                if (!mgr.prepareDraw(cmdCtx, DX12_VIEW_PROJ, flipY)) {
                    return;
                }

                if (Dx12StickyPass.ensure(encoder, colorTex.handle(), depthHandle, rt.width, rt.height)) {
                    try {
                        if (hasTranslucent) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuItemManager.PASS_TRANSLUCENT, texMgr,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                        if (hasGlint) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuItemManager.PASS_GLINT, texMgr,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                    } catch (Throwable t) {
                        Dx12StickyPass.flushIfOpen(encoder);
                        throw t;
                    }
                }
            } catch (Throwable t) {
                if (!dx12_translucentErrorLogged) {
                    dx12_translucentErrorLogged = true;
                    System.err.println("[dx12-gpu-item] executeTranslucent flush error: " + t);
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
