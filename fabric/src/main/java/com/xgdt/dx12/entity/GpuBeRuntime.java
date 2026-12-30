package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.Dx12GpuBlockEntitiesNative;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.Map;
import org.joml.Matrix4fc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lifecycle, upload flush, frame-uniform staging, and diagnostics helper for the
 * dedicated native D3D12 static block-entity engine ({@link Dx12GpuBlockEntitiesNative}).
 */
public final class GpuBeRuntime {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    private final ByteBuffer frameUniforms =
            ByteBuffer.allocateDirect(GpuBePalette.FRAME_UNIFORMS_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private boolean initAttempted = false;
    private boolean ready = false;

    public boolean ensureInitialized() {
        if (this.ready) {
            return Dx12GpuBlockEntitiesNative.isLibraryLoaded() && Dx12GpuBlockEntitiesNative.isReady();
        }
        if (this.initAttempted || !GpuBeConfig.ENABLED || !Dx12GpuBlockEntitiesNative.isLibraryLoaded()) {
            return false;
        }
        this.initAttempted = true;
        try {
            boolean ok = Dx12GpuBlockEntitiesNative.init(GpuBeConfig.MAX_INSTANCES);
            this.ready = ok;
            if (!ok) {
                LOGGER.warn("Dx12GpuBlockEntitiesNative.init failed, falling back to legacy static BE path: {}",
                        Dx12GpuBlockEntitiesNative.getLastError());
            }
            return ok;
        } catch (UnsatisfiedLinkError e) {
            this.ready = false;
            LOGGER.warn("Dx12GpuBlockEntitiesNative unavailable, falling back to legacy static BE path: {}",
                    e.toString());
            return false;
        }
    }

    public boolean isReady() {
        return this.ready && Dx12GpuBlockEntitiesNative.isLibraryLoaded() && Dx12GpuBlockEntitiesNative.isReady();
    }

    public boolean hasPendingUploads() {
        return this.ready && Dx12GpuBlockEntitiesNative.isLibraryLoaded()
                && Dx12GpuBlockEntitiesNative.hasPendingUploads();
    }

    public void flushUploads(long cmdCtx) {
        if (this.ready && cmdCtx != 0L && Dx12GpuBlockEntitiesNative.isLibraryLoaded()) {
            Dx12GpuBlockEntitiesNative.flushUploads(cmdCtx);
        }
    }

    public boolean hasSections() {
        return this.ready && Dx12GpuBlockEntitiesNative.isLibraryLoaded()
                && Dx12GpuBlockEntitiesNative.getSectionCount() > 0;
    }

    public void clearSections() {
        GpuBePalette.getInstance().clear();
        if (this.ready && Dx12GpuBlockEntitiesNative.isLibraryLoaded()) {
            Dx12GpuBlockEntitiesNative.clearSections();
        }
    }

    public void shutdown() {
        GpuBePalette.getInstance().clear();
        if (this.ready && Dx12GpuBlockEntitiesNative.isLibraryLoaded()) {
            Dx12GpuBlockEntitiesNative.shutdown();
        }
        this.ready = false;
        this.initAttempted = false;
    }

    public boolean prepareAndCull(long cmdCtx, Matrix4fc viewProj, double camX, double camY, double camZ,
                                  float l0x, float l0y, float l0z, float l1x, float l1y, float l1z,
                                  float fogR, float fogG, float fogB, float fogA,
                                  float fogStart, float fogEnd, float alphaCutoff,
                                  long lightmapViewHandle, boolean hasDepth, boolean flipY) {
        if (!GpuBeConfig.shouldUseGpuBe() || !hasSections() || cmdCtx == 0L || viewProj == null) {
            return false;
        }
        boolean enableHiZ = GpuBeConfig.HIZ_ENABLED && hasDepth;
        float maxDist = GpuBeConfig.MAX_DIST_BLOCKS;
        int flags = GpuBePalette.UF_REVERSE_Z
                | (flipY ? GpuBePalette.UF_FLIP_Y : 0)
                | (fogA > 0.0f ? GpuBePalette.UF_ENABLE_FOG : 0)
                | (enableHiZ ? GpuBePalette.UF_ENABLE_HIZ : 0)
                | (maxDist > 0.0f ? GpuBePalette.UF_ENABLE_DIST_CULL : 0);
        GpuBePalette.writeFrameUniforms(
                this.frameUniforms, viewProj, camX, camY, camZ,
                l0x, l0y, l0z, l1x, l1y, l1z,
                fogR, fogG, fogB, fogA, fogStart, fogEnd, alphaCutoff,
                flags, maxDist);
        if (!Dx12GpuBlockEntitiesNative.setFrameUniforms(cmdCtx, this.frameUniforms, 0)) {
            return false;
        }
        return Dx12GpuBlockEntitiesNative.prepareAndCull(
                cmdCtx, camX, camY, camZ, lightmapViewHandle,
                hasDepth, flipY, enableHiZ, maxDist);
    }

    public void drawPrepared(long cmdCtx, boolean hasDepth, int width, int height) {
        if (this.ready && cmdCtx != 0L && Dx12GpuBlockEntitiesNative.isLibraryLoaded()) {
            Dx12GpuBlockEntitiesNative.drawPrepared(cmdCtx, hasDepth, width, height);
        }
    }

    public void render(long cmdCtx, Matrix4fc viewProj, double camX, double camY, double camZ,
                       float l0x, float l0y, float l0z, float l1x, float l1y, float l1z,
                       float fogR, float fogG, float fogB, float fogA,
                       float fogStart, float fogEnd, float alphaCutoff,
                       long lightmapViewHandle, boolean hasDepth, boolean flipY, int width, int height) {
        if (prepareAndCull(cmdCtx, viewProj, camX, camY, camZ, l0x, l0y, l0z, l1x, l1y, l1z,
                fogR, fogG, fogB, fogA, fogStart, fogEnd, alphaCutoff,
                lightmapViewHandle, hasDepth, flipY)) {
            drawPrepared(cmdCtx, hasDepth, width, height);
        }
    }

    public Map<String, Object> snapshotDiag() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", GpuBeConfig.ENABLED);
        boolean rdy = isReady();
        m.put("ready", rdy);
        if (rdy) {
            m.put("sections", Dx12GpuBlockEntitiesNative.getSectionCount());
            m.put("drawRanges", Dx12GpuBlockEntitiesNative.getDrawRangeCount());
            m.put("instances", Dx12GpuBlockEntitiesNative.getInstanceCount());
            m.put("bases", Dx12GpuBlockEntitiesNative.getBasisCount());
            m.put("meshes", Dx12GpuBlockEntitiesNative.getMeshCount());
            m.put("sprites", Dx12GpuBlockEntitiesNative.getSpriteCount());
            m.put("lastError", Dx12GpuBlockEntitiesNative.getLastError());
        } else {
            m.put("sections", 0);
            m.put("drawRanges", 0);
            m.put("instances", 0);
            m.put("bases", 0);
            m.put("meshes", 0);
            m.put("sprites", 0);
            m.put("lastError", null);
        }
        return m;
    }
}
