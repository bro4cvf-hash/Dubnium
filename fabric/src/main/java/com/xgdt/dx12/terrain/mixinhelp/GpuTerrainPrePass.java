package com.xgdt.dx12.terrain.mixinhelp;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.xgdt.dx12.dx12.ActiveLevelProjection;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12FrameGraph;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import com.xgdt.dx12.terrain.GpuTerrainFogState;
import com.xgdt.dx12.terrain.GpuTerrainManager;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

/**
 * Runs GPU terrain prologue, Hi-Z evaluation, and culling before MC 26.3 opens the
 * main {@code RenderPass} in {@code LevelRenderer#lambda$addMainPass$0}.
 */
public final class GpuTerrainPrePass {
    private static final Matrix4f VIEW_PROJ = new Matrix4f();
    private static final VarHandle CAMERA_PROJECTION_VH;
    private static boolean culledThisFrame;
    private static boolean errorLogged;

    static {
        VarHandle vh = null;
        try {
            vh = MethodHandles.privateLookupIn(Camera.class, MethodHandles.lookup())
                    .findVarHandle(Camera.class, "projection", Projection.class);
        } catch (Throwable ignored) {
            // Fall back to default near/far planes.
        }
        CAMERA_PROJECTION_VH = vh;
    }

    private GpuTerrainPrePass() {}

    public static void resetFrame() {
        culledThisFrame = false;
    }

    public static boolean isCulledThisFrame() {
        return culledThisFrame;
    }

    public static Projection getCameraProjection(Camera camera) {
        VarHandle vh = CAMERA_PROJECTION_VH;
        return vh == null ? null : (Projection) vh.get(camera);
    }

    public static void prepareAndCullPrePass() {
        culledThisFrame = false;
        try {
            GpuTerrainManager mgr = GpuTerrainManager.getInstance();
            if (!mgr.ensureInitialized() || !mgr.isActive()) {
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
            if (!(rt.getDepthTexture() instanceof Dx12GpuTexture dx12Depth)) {
                return;
            }
            long depthHandle = dx12Depth.handle();
            if (depthHandle == 0L) {
                return;
            }
            Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
            if (encoder == null || encoder.dx12HasActiveRenderPass()) {
                return;
            }
            long cmdCtx = encoder.dx12NativeHandle();
            if (cmdCtx == 0L) {
                return;
            }
            encoder.dx12EnsureListOpen();

            Vec3 camPos = camera.position();
            ActiveLevelProjection.computeViewProj(camera, VIEW_PROJ);
            float nearPlane = Camera.PROJECTION_Z_NEAR;
            float farPlane = 1000.0f;
            Projection proj = getCameraProjection(camera);
            if (proj != null) {
                nearPlane = proj.zNear();
                farPlane = proj.zFar();
            }

            float fogEnd = GpuTerrainFogState.isFogCullAllowed() ? GpuTerrainFogState.getEffectiveFogEnd() : 0.0f;
            Dx12StickyPass.flushIfOpen(encoder);
            Dx12FrameGraph.runPrologueIfNeeded(encoder, 0L, 0, 0, 0, false);
            culledThisFrame = mgr.flushAndCull(
                    cmdCtx,
                    VIEW_PROJ,
                    camPos.x, camPos.y, camPos.z,
                    nearPlane, farPlane,
                    0.0f, 0.0f, 0.0f, 0.0f,
                    0.0f, fogEnd,
                    depthHandle,
                    false,
                    rt.width, rt.height,
                    false);
        } catch (Throwable t) {
            if (!errorLogged) {
                errorLogged = true;
                System.err.println("[dx12-terrain] prepareAndCullPrePass error: " + t);
            }
        }
    }
}
