package com.xgdt.dx12.terrain;

import com.xgdt.dx12.dx12.Dx12GpuTerrainNative;
import com.xgdt.dx12.dx12.Dx12RenderProf;

/**
 * Handles per-frame Hi-Z evaluation, frustum/Hi-Z culling dispatch, and draw pass recording.
 */
final class GpuTerrainCullRenderer {
    private GpuTerrainCullRenderer() {}

    static boolean flushAndCull(
            GpuTerrainManager mgr,
            GpuTerrainResidencyState state,
            GpuTerrainFadeController fadeController,
            GpuTerrainFrameUniforms uniforms,
            long cmdCtx,
            org.joml.Matrix4fc viewProj,
            double camX, double camY, double camZ,
            float nearPlane, float farPlane,
            float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd,
            long depthTexHandle,
            boolean flipY,
            int width, int height) {
        return flushAndCull(mgr, state, fadeController, uniforms,
                cmdCtx, viewProj, camX, camY, camZ, nearPlane, farPlane,
                fogR, fogG, fogB, fogA, fogStart, fogEnd,
                depthTexHandle, flipY, width, height, true);
    }

    static boolean flushAndCull(
            GpuTerrainManager mgr,
            GpuTerrainResidencyState state,
            GpuTerrainFadeController fadeController,
            GpuTerrainFrameUniforms uniforms,
            long cmdCtx,
            org.joml.Matrix4fc viewProj,
            double camX, double camY, double camZ,
            float nearPlane, float farPlane,
            float fogR, float fogG, float fogB, float fogA,
            float fogStart, float fogEnd,
            long depthTexHandle,
            boolean flipY,
            int width, int height,
            boolean allowTwoPhase) {
        state.useTwoPhaseThisFrame = false;
        if (!mgr.ensureInitialized() || !mgr.refreshActive()) {
            return false;
        }
        if (cmdCtx == 0L || viewProj == null || width <= 0 || height <= 0) {
            return false;
        }

        mgr.consumeClearIfRequested();

        // Uploads/removals are committed atomically inside beginPrepareFrame() BEFORE
        // prepareChunkRenders() queries isSectionResident() / hasTranslucentResident().
        // Never mutate `sections` or upload new geometry here, or both GPU and vanilla
        // would draw the same translucent water chunk on the upload frame.

        int hizWidth = width;
        int hizHeight = height;
        int hizMipCount = GpuTerrainConstants.computeMipCount(hizWidth, hizHeight);
        int activeMaxSlot = state.highWaterSlot;

        int frameFlags = GpuTerrainConstants.FRAME_FLAG_REVERSE_Z;
        if (flipY) {
            frameFlags |= GpuTerrainConstants.FRAME_FLAG_FLIP_Y;
        }
        if (GpuTerrainConfig.isBucketCullEnabled()) {
            frameFlags |= GpuTerrainConstants.FRAME_FLAG_ENABLE_BUCKET_CULL;
        }
        boolean wantHiZ = GpuTerrainConfig.isHiZEnabled() && depthTexHandle != 0L;
        viewProj.get(state.curViewProj);
        state.uploadCamX = camX;
        state.uploadCamY = camY;
        state.uploadCamZ = camZ;
        // depthTexHandle holds the PREVIOUS frame's depth buffer at OPAQUE HEAD.
        // Without reprojection, testing current viewProj against a mismatched-pose Hi-Z
        // falsely culls visible terrain and water chunks (flickering / missing sections).
        // Only build and enable Hi-Z culling when the previous frame's depth matches this pose.
        boolean cameraMatchesPrevDepth = wantHiZ && state.hasPrevFrame && !state.hizDirty
                && depthTexHandle == state.lastHizDepthHandle
                && width == state.lastHizWidth && height == state.lastHizHeight
                && camX == state.prevCamX && camY == state.prevCamY && camZ == state.prevCamZ;
        if (cameraMatchesPrevDepth) {
            for (int i = 0; i < 16; i++) {
                if (Float.floatToRawIntBits(state.curViewProj[i]) != Float.floatToRawIntBits(state.prevViewProj[i])) {
                    cameraMatchesPrevDepth = false;
                    break;
                }
            }
        }
        boolean twoPhaseHiZ = allowTwoPhase && GpuTerrainConstants.TWO_PHASE_HIZ_ENABLED
                && wantHiZ && !cameraMatchesPrevDepth && state.twoPhaseHiZSupported
                && activeMaxSlot > 0 && activeMaxSlot >= GpuTerrainConstants.TWO_PHASE_HIZ_MIN_SECTIONS;
        if (twoPhaseHiZ) {
            state.useTwoPhaseThisFrame = true;
            // Phase 1 ignores Hi-Z in the AS shader; Phase 2 (and CUTOUT) test against
            // the freshly built Phase 1 current-frame Hi-Z pyramid.
            frameFlags |= GpuTerrainConstants.FRAME_FLAG_HIZ_VALID | GpuTerrainConstants.FRAME_FLAG_ENABLE_HIZ;
        } else {
            state.useTwoPhaseThisFrame = false;
            if (cameraMatchesPrevDepth) {
                frameFlags |= GpuTerrainConstants.FRAME_FLAG_HIZ_VALID | GpuTerrainConstants.FRAME_FLAG_ENABLE_HIZ;
            }
        }
        boolean fadeInEnabled = GpuTerrainConstants.isTerrainFadeInEnabled();
        frameFlags |= GpuTerrainConstants.buildFeatureFrameFlags(
                GpuTerrainConstants.isTerrainRgssEnabled(), fadeInEnabled);
        if (GpuTerrainConfig.isGraphCullEnabled() && state.graphVis.upload(cmdCtx)) {
            frameFlags |= GpuTerrainConstants.FRAME_FLAG_GRAPH_CULL;
        }
        if (GpuTerrainConfig.shouldUseFogCull() && fogEnd > 0.0f) {
            frameFlags |= GpuTerrainConstants.FRAME_FLAG_ENABLE_FOG_CULL;
        }
        if (fadeInEnabled) {
            if (fadeController.hasActiveFading()) {
                fadeController.updateFadingSections(cmdCtx, System.nanoTime(), state.descStaging);
            }
        } else if (fadeController.hasActiveFading()) {
            fadeController.finishAllFadingSections(cmdCtx, state.descStaging);
        }

        // Write frame uniforms BEFORE buildHiZ so gState.lastFrameFlags (isReverseZ)
        // is already current on frame 1! Also pass activeMaxSlot (not sections.size())
        // so unloaded slot holes never truncate high-slot sections.
        uniforms.writeFrameUniforms(
                viewProj, camX, camY, camZ,
                nearPlane, farPlane,
                hizWidth, hizHeight, hizMipCount,
                activeMaxSlot, activeMaxSlot * 7, activeMaxSlot * 7,
                fogR, fogG, fogB, fogA,
                fogStart, fogEnd, GpuTerrainConstants.DEFAULT_ALPHA_CUTOFF, frameFlags);

        if (!Dx12GpuTerrainNative.setFrameUniforms(cmdCtx, uniforms.frameUniformsStaging, 0)) {
            state.useTwoPhaseThisFrame = false;
            return false;
        }

        if (wantHiZ) {
            if (twoPhaseHiZ) {
                // Hi-Z pyramid will be built right after Phase 1 renders occluders into current-frame depth.
                state.hizValidForPrevDepth = false;
            } else if (cameraMatchesPrevDepth) {
                if (!state.hizValidForPrevDepth) {
                    Dx12GpuTerrainNative.buildHiZ(cmdCtx, depthTexHandle, width, height);
                    state.hizValidForPrevDepth = true;
                }
            } else {
                state.hizValidForPrevDepth = false;
                // Wait one frame after terrain upload/removal so depth reflects the new geometry.
                state.hizDirty = false;
            }
            state.lastHizDepthHandle = depthTexHandle;
            state.lastHizWidth = width;
            state.lastHizHeight = height;
            state.prevCamX = camX;
            state.prevCamY = camY;
            state.prevCamZ = camZ;
            System.arraycopy(state.curViewProj, 0, state.prevViewProj, 0, 16);
            state.hasPrevFrame = true;
        }
        state.hizBuiltOnce = true;

        if (activeMaxSlot > 0) {
            Dx12GpuTerrainNative.dispatchCull(cmdCtx, activeMaxSlot);
        }
        return true;
    }

    static void renderTranslucent(
            GpuTerrainManager mgr,
            GpuTerrainResidencyState state,
            long cmdCtx,
            long atlasHandle,
            long lightmapHandle,
            long samplerHandle,
            boolean hasDepth,
            boolean flipY,
            int width, int height) {
        if (!mgr.isActive() || !GpuTerrainConfig.isWaterEnabled() || cmdCtx == 0L || state.highWaterSlot <= 0) {
            return;
        }
        Dx12GpuTerrainNative.renderTranslucent(
                cmdCtx, atlasHandle, lightmapHandle, samplerHandle,
                hasDepth, flipY, width, height);
        Dx12RenderProf.recordWave(Dx12RenderProf.WAVE_TRANSLUCENT, 1, 0, 0L);
    }
}
