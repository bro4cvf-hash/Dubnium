package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.ActiveLevelProjection;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import com.xgdt.dx12.entity.GpuEntityConfig;
import com.xgdt.dx12.entity.GpuEntityManager;
import com.xgdt.dx12.entity.GpuEntityOutlineFlush;
import com.xgdt.dx12.entity.GpuEntityPrePass;
import java.util.Collection;
import java.util.function.Predicate;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Coordinates per-frame GPU entity lifecycle with MC 26.2's {@link FeatureRenderDispatcher}:
 * <ul>
 *   <li>Resets per-frame instance buffers on {@link FeatureRenderDispatcher#prepareFrame}.</li>
 *   <li>Flushes {@code SOLID}/{@code CUTOUT} entity draws after {@code PreparedFrame#executeSolid()}.</li>
 *   <li>Flushes {@code TRANSLUCENT} entity draws and instanced blob shadows after
 *       {@code PreparedFrame#executeTranslucent()}.</li>
 * </ul>
 */
@Mixin(FeatureRenderDispatcher.class)
public abstract class FeatureRenderDispatcherGpuEntityMixin {

    @Unique
    private static boolean dx12_beginErrorLogged;

    @Inject(method = "prepareFrame", at = @At("HEAD"), remap = false)
    private void dx12_gpuEntitiesBeginFrame(
            SubmitNodeStorage submitNodeStorage,
            CallbackInfoReturnable<FeatureRenderDispatcher.PreparedFrame> cir) {
        try {
            if (!GpuEntityConfig.shouldUseGpuEntities() || GpuEntityConfig.isOffscreenOrGuiPass()) {
                return;
            }
            GpuEntityManager mgr = GpuEntityManager.getInstance();
            if (mgr.ensureInitialized()) {
                mgr.beginPrepareFrame();
            }
        } catch (Throwable t) {
            if (!dx12_beginErrorLogged) {
                dx12_beginErrorLogged = true;
                System.err.println("[dx12-gpu-entity] prepareFrame beginFrame error: " + t);
            }
        }
    }

    @Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
    public abstract static class PreparedFrameMixin {

        @Shadow
        private FeatureFrameContext context;

        @Unique
        private static final Identifier DX12_SHADOW_TEX =
                Identifier.withDefaultNamespace("textures/misc/shadow.png");

        @Unique
        private static final Matrix4f DX12_VIEW_PROJ = new Matrix4f();

        @Unique
        private static boolean dx12_solidErrorLogged;

        @Unique
        private static boolean dx12_translucentErrorLogged;

        @SuppressWarnings("unchecked")
        @Redirect(
                method = "clearGroups",
                at = @At(
                        value = "INVOKE",
                        target = "Ljava/util/Collection;removeIf(Ljava/util/function/Predicate;)Z"),
                remap = false)
        private static boolean dx12_clearGroupsFast(Collection<?> groups, Predicate<?> filter) {
            if (groups.isEmpty()) {
                return false;
            }
            return groups.removeIf((Predicate<Object>) filter);
        }

        @Inject(method = "executeSolid", at = @At("RETURN"), remap = false)
        private void dx12_gpuEntitiesFlushSolid(CallbackInfo ci) {
            try {
                if (!GpuEntityConfig.shouldUseGpuEntities() || GpuEntityConfig.isOffscreenOrGuiPass()) {
                    return;
                }
                Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
                if (encoder == null) return;
                boolean inActivePass = encoder.dx12HasActiveRenderPass();
                GpuEntityManager mgr = GpuEntityManager.getInstance();
                boolean hasStatic = false;
                if (mgr.consumeWorldStaticDraw()) {
                    if (!inActivePass) com.xgdt.dx12.entity.StaticBlockEntityCache.getInstance().flushPendingNativeSync(mgr);
                    hasStatic = mgr.hasStaticSections();
                }
                boolean hasSolid = mgr.getSolidCount() > 0;
                boolean hasCutout = mgr.getCutoutCount() > 0;
                boolean hasCutoutCull = mgr.getCutoutCullCount() > 0;
                if (!hasSolid && !hasCutout && !hasCutoutCull && !hasStatic) return;
                if (inActivePass && !GpuEntityPrePass.isPreparedThisFrame()) return;
                if (!inActivePass) encoder.dx12EnsureListOpen();
                long cmdCtx = encoder.dx12NativeHandle();
                Minecraft mc = Minecraft.getInstance();
                if (cmdCtx == 0L || mc == null || mc.gameRenderer == null) return;
                RenderTarget rt = mc.gameRenderer.mainRenderTarget();
                Camera camera = mc.gameRenderer.mainCamera();
                if (rt == null || rt.width <= 0 || rt.height <= 0 || camera == null) return;
                if (!(rt.getColorTexture() instanceof Dx12GpuTexture colorTex)) return;
                long lightmapHandle = dx12_getLightmapHandle(mc);
                if (lightmapHandle == 0L) return;

                ActiveLevelProjection.computeViewProj(camera, DX12_VIEW_PROJ);
                long depthHandle = (rt.getDepthTexture() instanceof Dx12GpuTexture depthTex)
                        ? depthTex.handle()
                        : 0L;
                boolean hasDepth = depthHandle != 0L;
                boolean flipY = false;

                if (inActivePass) {
                    GpuEntityPrePass.drawSolidInActivePass(encoder, mgr, cmdCtx, camera,
                            lightmapHandle, hasDepth, flipY, rt.width, rt.height,
                            hasStatic, hasSolid, hasCutout, hasCutoutCull);
                    return;
                }

                // Only break the open sticky pass if new mesh/skin/bootstrap uploads require barriers.
                // setFrameUniforms writes to the mapped UPLOAD ring and is safe inside a render pass.
                if (mgr.hasPendingUploads()) {
                    Dx12StickyPass.flushIfOpen(encoder);
                }
                if (!mgr.prepareDraw(cmdCtx, DX12_VIEW_PROJ, flipY)) {
                    return;
                }

                if (Dx12StickyPass.ensure(encoder, colorTex.handle(), depthHandle, rt.width, rt.height)) {
                    try {
                        if (hasStatic) {
                            var camPos = camera.position();
                            mgr.renderStaticSectionsWithViewProj(
                                    cmdCtx, DX12_VIEW_PROJ, camPos.x, camPos.y, camPos.z,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                        if (hasSolid) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuEntityManager.PASS_SOLID,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                        if (hasCutout) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuEntityManager.PASS_CUTOUT,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                        if (hasCutoutCull) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuEntityManager.PASS_CUTOUT_CULL,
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
                    System.err.println("[dx12-gpu-entity] executeSolid flush error: " + t);
                }
            }
        }

        @Inject(method = "executeTranslucent", at = @At("RETURN"), remap = false)
        private void dx12_gpuEntitiesFlushTranslucent(CallbackInfo ci) {
            try {
                if (!GpuEntityConfig.shouldUseGpuEntities() || GpuEntityConfig.isOffscreenOrGuiPass()) {
                    return;
                }
                GpuEntityManager mgr = GpuEntityManager.getInstance();
                boolean hasTranslucent = mgr.getTranslucentCount() > 0;
                boolean hasDecal = mgr.getDecalCount() > 0;
                boolean hasGlint = mgr.getGlintCount() > 0;
                boolean hasShadows = mgr.getShadowCount() > 0;
                if (!hasTranslucent && !hasDecal && !hasGlint && !hasShadows) {
                    return;
                }

                Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
                if (encoder == null) return;
                boolean inActivePass = encoder.dx12HasActiveRenderPass();
                if (inActivePass && !GpuEntityPrePass.isPreparedThisFrame()) return;
                if (!inActivePass) encoder.dx12EnsureListOpen();
                long cmdCtx = encoder.dx12NativeHandle();
                Minecraft mc = Minecraft.getInstance();
                if (cmdCtx == 0L || mc == null || mc.gameRenderer == null) return;
                RenderTarget rt = mc.gameRenderer.mainRenderTarget();
                Camera camera = mc.gameRenderer.mainCamera();
                if (rt == null || rt.width <= 0 || rt.height <= 0 || camera == null) return;
                if (!(rt.getColorTexture() instanceof Dx12GpuTexture colorTex)) return;

                boolean needsLightmap = hasTranslucent || hasDecal || hasGlint;
                long lightmapHandle = needsLightmap ? dx12_getLightmapHandle(mc) : 0L;
                long shadowTexHandle = hasShadows ? dx12_getShadowTexHandle(mc) : 0L;
                boolean drawTranslucent = hasTranslucent && lightmapHandle != 0L;
                boolean drawDecal = hasDecal && lightmapHandle != 0L;
                boolean drawGlint = hasGlint && lightmapHandle != 0L;
                boolean drawShadows = hasShadows && shadowTexHandle != 0L;
                if (!drawTranslucent && !drawDecal && !drawGlint && !drawShadows) {
                    return;
                }

                ActiveLevelProjection.computeViewProj(camera, DX12_VIEW_PROJ);
                long depthHandle = (rt.getDepthTexture() instanceof Dx12GpuTexture depthTex)
                        ? depthTex.handle()
                        : 0L;
                boolean hasDepth = depthHandle != 0L;
                boolean flipY = false;

                if (inActivePass) {
                    GpuEntityPrePass.drawTranslucentInActivePass(encoder, mgr, cmdCtx,
                            lightmapHandle, shadowTexHandle, hasDepth, flipY, rt.width, rt.height,
                            drawTranslucent, drawDecal, drawGlint, drawShadows);
                    return;
                }

                // Only break the open sticky pass if new mesh/skin/bootstrap uploads require barriers.
                // setFrameUniforms writes to the mapped UPLOAD ring and is safe inside a render pass.
                if (mgr.hasPendingUploads()) {
                    Dx12StickyPass.flushIfOpen(encoder);
                }
                if (!mgr.prepareDraw(cmdCtx, DX12_VIEW_PROJ, flipY)) {
                    return;
                }

                if (Dx12StickyPass.ensure(encoder, colorTex.handle(), depthHandle, rt.width, rt.height)) {
                    try {
                        if (drawTranslucent) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuEntityManager.PASS_TRANSLUCENT,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                        if (drawDecal) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuEntityManager.PASS_DECAL,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                        if (drawGlint) {
                            mgr.renderCapturedPass(
                                    cmdCtx, GpuEntityManager.PASS_GLINT,
                                    lightmapHandle, hasDepth, flipY, rt.width, rt.height);
                        }
                        if (drawShadows) {
                            mgr.renderCapturedShadows(
                                    cmdCtx, shadowTexHandle,
                                    hasDepth, flipY, rt.width, rt.height);
                        }
                    } catch (Throwable t) {
                        Dx12StickyPass.flushIfOpen(encoder);
                        throw t;
                    }
                }
            } catch (Throwable t) {
                if (!dx12_translucentErrorLogged) {
                    dx12_translucentErrorLogged = true;
                    System.err.println("[dx12-gpu-entity] executeTranslucent flush error: " + t);
                }
            }
        }

        @Inject(method = "executeOutline", at = @At("RETURN"), remap = false)
        private void dx12_gpuEntitiesFlushOutline(RenderPass renderPass, CallbackInfo ci) {
            GpuEntityOutlineFlush.flush(renderPass);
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

        @Unique
        private long dx12_getShadowTexHandle(Minecraft mc) {
            TextureManager texMgr = (this.context != null && this.context.textureManager() != null)
                    ? this.context.textureManager()
                    : mc.getTextureManager();
            if (texMgr == null) {
                return 0L;
            }
            AbstractTexture tex = texMgr.getTexture(DX12_SHADOW_TEX);
            if (tex == null) {
                return 0L;
            }
            GpuTextureView view = tex.getTextureView();
            if (view instanceof Dx12GpuTextureView dx12Shadow) {
                return dx12Shadow.handle();
            }
            return 0L;
        }
    }
}
