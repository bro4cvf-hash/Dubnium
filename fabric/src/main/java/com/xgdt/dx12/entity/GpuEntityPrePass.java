package com.xgdt.dx12.entity;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.ActiveLevelProjection;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

/**
 * Runs GPU entity/block-entity uploads, resource state transitions, and static BE
 * compute culling BEFORE MC 26.3 opens the main {@code RenderPass} in
 * {@code LevelRenderer#lambda$addMainPass$0}, so {@code executeSolid} and
 * {@code executeTranslucent} record barrier-free draws inside the active pass.
 */
public final class GpuEntityPrePass {
    private static final Identifier SHADOW_TEX =
            Identifier.withDefaultNamespace("textures/misc/shadow.png");
    private static final Matrix4f VIEW_PROJ = new Matrix4f();
    private static boolean preparedThisFrame;
    private static boolean beCulledThisFrame;
    private static boolean errorLogged;

    private GpuEntityPrePass() {}

    public static void resetFrame() {
        preparedThisFrame = false;
        beCulledThisFrame = false;
    }

    public static boolean isPreparedThisFrame() {
        return preparedThisFrame;
    }

    public static boolean isBeCulledThisFrame() {
        return beCulledThisFrame;
    }

    public static void preparePrePass() {
        preparedThisFrame = false;
        beCulledThisFrame = false;
        try {
            if (!GpuEntityConfig.shouldUseGpuEntities() || GpuEntityConfig.isOffscreenOrGuiPass()) {
                return;
            }
            GpuEntityManager mgr = GpuEntityManager.getInstance();
            if (!mgr.isInitialized()) {
                return;
            }
            Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
            if (encoder == null || encoder.dx12HasActiveRenderPass()) {
                return;
            }
            if (mgr.isWorldStaticPending()) {
                StaticBlockEntityCache.getInstance().flushPendingNativeSync(mgr);
            }
            boolean hasShadows = mgr.getShadowCount() > 0;
            boolean hasDynamic = mgr.getSolidCount() > 0 || mgr.getCutoutCount() > 0
                    || mgr.getCutoutCullCount() > 0 || mgr.getTranslucentCount() > 0
                    || mgr.getDecalCount() > 0 || mgr.getGlintCount() > 0
                    || mgr.getOutlineCount() > 0;
            if (!hasDynamic && !hasShadows && !mgr.hasPendingUploads() && !mgr.hasStaticSections()) {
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
            long cmdCtx = encoder.dx12NativeHandle();
            if (cmdCtx == 0L) {
                return;
            }
            encoder.dx12EnsureListOpen();
            Dx12StickyPass.flushIfOpen(encoder);

            long lightmapHandle = getLightmapHandle(mc);
            long shadowTexHandle = hasShadows ? getShadowTexHandle(mc) : 0L;
            long depthHandle = (rt.getDepthTexture() instanceof Dx12GpuTexture depthTex)
                    ? depthTex.handle()
                    : 0L;
            boolean hasDepth = depthHandle != 0L;

            ActiveLevelProjection.computeViewProj(camera, VIEW_PROJ);
            Vec3 camPos = camera.position();
            beCulledThisFrame = mgr.preparePrePass(
                    cmdCtx, VIEW_PROJ, camPos.x, camPos.y, camPos.z,
                    lightmapHandle, shadowTexHandle, hasDepth, false);
            preparedThisFrame = true;
        } catch (Throwable t) {
            if (!errorLogged) {
                errorLogged = true;
                System.err.println("[dx12-gpu-entity] preparePrePass error: " + t);
            }
        }
    }

    public static void drawSolidInActivePass(
            Dx12CommandEncoderBackend encoder, GpuEntityManager mgr, long cmdCtx,
            Camera camera, long lightmapHandle, boolean hasDepth, boolean flipY,
            int width, int height, boolean hasStatic, boolean hasSolid,
            boolean hasCutout, boolean hasCutoutCull) {
        try {
            if (hasStatic) {
                if (beCulledThisFrame) {
                    mgr.drawPreparedBe(cmdCtx, hasDepth, width, height);
                }
                Vec3 camPos = camera.position();
                mgr.renderStaticSections(cmdCtx, camPos.x, camPos.y, camPos.z,
                        lightmapHandle, hasDepth, flipY, width, height);
            }
            if (hasSolid) {
                mgr.renderCapturedPass(cmdCtx, GpuEntityManager.PASS_SOLID,
                        lightmapHandle, hasDepth, flipY, width, height);
            }
            if (hasCutout) {
                mgr.renderCapturedPass(cmdCtx, GpuEntityManager.PASS_CUTOUT,
                        lightmapHandle, hasDepth, flipY, width, height);
            }
            if (hasCutoutCull) {
                mgr.renderCapturedPass(cmdCtx, GpuEntityManager.PASS_CUTOUT_CULL,
                        lightmapHandle, hasDepth, flipY, width, height);
            }
        } finally {
            encoder.dx12InvalidateActivePassState();
        }
    }

    public static void drawTranslucentInActivePass(
            Dx12CommandEncoderBackend encoder, GpuEntityManager mgr, long cmdCtx,
            long lightmapHandle, long shadowTexHandle, boolean hasDepth, boolean flipY,
            int width, int height, boolean drawTranslucent, boolean drawDecal,
            boolean drawGlint, boolean drawShadows) {
        try {
            if (drawTranslucent) {
                mgr.renderCapturedPass(cmdCtx, GpuEntityManager.PASS_TRANSLUCENT,
                        lightmapHandle, hasDepth, flipY, width, height);
            }
            if (drawDecal) {
                mgr.renderCapturedPass(cmdCtx, GpuEntityManager.PASS_DECAL,
                        lightmapHandle, hasDepth, flipY, width, height);
            }
            if (drawGlint) {
                mgr.renderCapturedPass(cmdCtx, GpuEntityManager.PASS_GLINT,
                        lightmapHandle, hasDepth, flipY, width, height);
            }
            if (drawShadows) {
                mgr.renderCapturedShadows(cmdCtx, shadowTexHandle,
                        hasDepth, flipY, width, height);
            }
        } finally {
            encoder.dx12InvalidateActivePassState();
        }
    }

    private static long getLightmapHandle(Minecraft mc) {
        GpuTextureView view = mc.gameRenderer.lightmap();
        return (view instanceof Dx12GpuTextureView dx12Lm) ? dx12Lm.handle() : 0L;
    }

    private static long getShadowTexHandle(Minecraft mc) {
        TextureManager texMgr = mc.getTextureManager();
        if (texMgr == null) {
            return 0L;
        }
        AbstractTexture tex = texMgr.getTexture(SHADOW_TEX);
        if (tex == null) {
            return 0L;
        }
        GpuTextureView view = tex.getTextureView();
        return (view instanceof Dx12GpuTextureView dx12Shadow) ? dx12Shadow.handle() : 0L;
    }
}
