package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.ActiveLevelProjection;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import com.xgdt.dx12.particle.GpuParticleConfig;
import com.xgdt.dx12.particle.GpuParticleManager;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureManager;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts surviving quad particles in {@link QuadParticleRenderState#add} and routes them
 * to {@link GpuParticleManager} for GPU-driven instanced rendering.
 *
 * <p>Uses {@code priority = 1500} so {@link ParticleCullingMixin} (default priority {@code 1000})
 * runs first and drops culled particles before capture.
 *
 * <p>Note: MC 26.2 {@code QuadParticleRenderState#submit} runs during the extraction phase
 * (it only forwards to {@code SubmitNodeCollector#submitQuadParticleGroup} when
 * {@code particleCount > 0}). Flushing is therefore performed on
 * {@code FeatureRenderDispatcher$PreparedFrame#executeTranslucentAfterTerrain} (via
 * {@link PreparedFrameMixin}) so GPU draws happen during the particle render phase and even
 * when all quad particles were captured on the GPU ({@code particleCount == 0}).
 */
@Mixin(value = QuadParticleRenderState.class, priority = 1500)
public class QuadParticleRenderStateGpuMixin {

    @Unique
    private static boolean dx12$captureErrorLogged;

    @Inject(method = "add", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$captureQuadParticle(
        SingleQuadParticle.Layer layer,
        float x, float y, float z,
        float qx, float qy, float qz, float qw,
        float size,
        float u0, float u1, float v0, float v1,
        int color,
        int light,
        CallbackInfo ci
    ) {
        if (!GpuParticleConfig.shouldUseGpuParticles()) {
            return;
        }
        // MC 26.3 RenderPearl invokes executeTranslucentAfterTerrain inside an active RenderPass,
        // and dx12_gpu_particles compute culling/barriers require !inRenderPass. Let vanilla render
        // particles instead of cancelling and swallowing them.
        if (Boolean.TRUE) {
            return;
        }
        try {
            GpuParticleManager mgr = GpuParticleManager.getInstance();
            if (!mgr.ensureInitialized()) {
                return;
            }
            if (!mgr.isInFrame()) {
                mgr.beginFrame();
            }
            if (mgr.capture(layer, x, y, z, qx, qy, qz, qw, size, u0, u1, v0, v1, color, light)) {
                ci.cancel();
            }
        } catch (Throwable t) {
            if (!dx12$captureErrorLogged) {
                dx12$captureErrorLogged = true;
                System.err.println("[dx12-gpu-particle] capture error: " + t);
            }
        }
    }

    /**
     * Flushes captured GPU particles at the end of {@code executeTranslucentAfterTerrain}
     * (the MC 26.2 phase where translucent quad particles are rendered), inside a LOAD render pass.
     */
    @Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
    public abstract static class PreparedFrameMixin {

        @Shadow
        private FeatureFrameContext context;

        @Unique
        private static final Matrix4f DX12_VIEW_PROJ = new Matrix4f();

        @Unique
        private static boolean dx12$flushErrorLogged;

        @Inject(method = "executeTranslucentAfterTerrain", at = @At("RETURN"), remap = false)
        private void dx12$flushGpuParticles(CallbackInfo ci) {
            try {
                if (!GpuParticleConfig.shouldUseGpuParticles()) {
                    return;
                }
                GpuParticleManager mgr = GpuParticleManager.getInstance();
                if (mgr.getTotalCapturedCount() <= 0) {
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
                TextureManager texMgr = (this.context != null && this.context.textureManager() != null)
                    ? this.context.textureManager()
                    : mc.getTextureManager();
                if (texMgr == null) {
                    return;
                }
                long lightmapHandle = dx12$getLightmapHandle(mc);
                if (lightmapHandle == 0L) {
                    return;
                }

                ActiveLevelProjection.computeViewProj(camera, DX12_VIEW_PROJ);
                long depthHandle = (rt.getDepthTexture() instanceof Dx12GpuTexture depthTex)
                    ? depthTex.handle()
                    : 0L;
                boolean hasDepth = depthHandle != 0L;
                boolean flipY = false;

                if (Dx12StickyPass.ensure(encoder, colorTex.handle(), depthHandle, rt.width, rt.height)) {
                    try {
                        mgr.flushAll(cmdCtx, DX12_VIEW_PROJ, texMgr, lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                    } catch (Throwable t) {
                        Dx12StickyPass.flushIfOpen(encoder);
                        throw t;
                    }
                }
            } catch (Throwable t) {
                if (!dx12$flushErrorLogged) {
                    dx12$flushErrorLogged = true;
                    System.err.println("[dx12-gpu-particle] executeTranslucentAfterTerrain flush error: " + t);
                }
            }
        }

        @Unique
        private long dx12$getLightmapHandle(Minecraft mc) {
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
