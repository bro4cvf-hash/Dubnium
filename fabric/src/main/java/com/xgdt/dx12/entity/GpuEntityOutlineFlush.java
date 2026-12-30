package com.xgdt.dx12.entity;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12RenderPassBackend;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * Flushes captured {@code OUTLINE_NO_CULL} entity instances into the active
 * {@code entityOutlineTarget} render pass with depth disabled.
 */
public final class GpuEntityOutlineFlush {
    private static final VarHandle FRONTEND_BACKEND;
    private static boolean errorLogged;

    static {
        VarHandle vh = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(
                    FrontendRenderPass.class, MethodHandles.lookup());
            vh = lookup.findVarHandle(
                    FrontendRenderPass.class, "backend", RenderPassBackend.class);
        } catch (Throwable t) {
            System.err.println("[dx12-gpu-entity] FrontendRenderPass.backend lookup failed: " + t);
        }
        FRONTEND_BACKEND = vh;
    }

    private GpuEntityOutlineFlush() {}

    public static void flush(RenderPass renderPass) {
        try {
            if (renderPass == null || FRONTEND_BACKEND == null) {
                return;
            }
            if (!GpuEntityConfig.shouldUseGpuEntities() || GpuEntityConfig.isOffscreenOrGuiPass()) {
                return;
            }
            GpuEntityManager mgr = GpuEntityManager.getInstance();
            if (mgr.getOutlineCount() <= 0 || !GpuEntityPrePass.isPreparedThisFrame()) {
                return;
            }
            Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
            if (encoder == null || !encoder.dx12HasActiveRenderPass()) {
                return;
            }
            long cmdCtx = encoder.dx12NativeHandle();
            if (cmdCtx == 0L) {
                return;
            }
            if (!(renderPass instanceof FrontendRenderPass frontend)) {
                return;
            }
            Object backend = FRONTEND_BACKEND.get(frontend);
            if (!(backend instanceof Dx12RenderPassBackend dx12Pass)) {
                return;
            }
            long colorHandle = dx12Pass.colorTargetHandle();
            int width = dx12Pass.outputWidth();
            int height = dx12Pass.outputHeight();
            if (colorHandle == 0L || width <= 0 || height <= 0) {
                return;
            }
            try {
                mgr.renderCapturedPass(
                        cmdCtx, GpuEntityManager.PASS_OUTLINE_NO_CULL,
                        0L, false, false, width, height);
            } finally {
                encoder.dx12InvalidateActivePassState();
            }
        } catch (Throwable t) {
            if (!errorLogged) {
                errorLogged = true;
                System.err.println("[dx12-gpu-entity] executeOutline flush error: " + t);
            }
        }
    }
}
