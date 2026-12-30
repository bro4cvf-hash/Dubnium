package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.dx12.ActiveLevelProjection;
import com.xgdt.dx12.dx12.Dx12CommandEncoderBackend;
import com.xgdt.dx12.dx12.Dx12Device;
import com.xgdt.dx12.dx12.Dx12FrameGraph;
import com.xgdt.dx12.dx12.Dx12GpuSampler;
import com.xgdt.dx12.dx12.Dx12GpuTexture;
import com.xgdt.dx12.dx12.Dx12GpuTextureView;
import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.dx12.Dx12StickyPass;
import com.xgdt.dx12.dx12.IrisGbufferRuntime;
import com.xgdt.dx12.terrain.GpuTerrainConfig;
import com.xgdt.dx12.terrain.GpuTerrainFogState;
import com.xgdt.dx12.terrain.GpuTerrainManager;
import com.xgdt.dx12.terrain.mixinhelp.GpuTerrainPrePass;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Dispatches GPU-driven terrain culling, Hi-Z update, and indirect {@code SOLID}/{@code CUTOUT}/
 * {@code TRANSLUCENT} rendering at the head of {@link ChunkSectionsToRender#renderGroup}.
 *
 * <p>Does not cancel {@code renderGroup}: {@link LevelRendererPrepareChunkPerfMixin} already
 * skips {@code SOLID}/{@code CUTOUT} (and {@code TRANSLUCENT} when GPU water is resident) for
 * GPU-resident sections, so the remaining vanilla pass renders only non-resident fallback
 * sections (0 draws when all sections are GPU-resident).
 */
@Mixin(ChunkSectionsToRender.class)
public class ChunkSectionsToRenderGpuTerrainMixin {
    @Unique
    private static final Matrix4f DX12_VIEW_PROJ = new Matrix4f();

    @Unique
    private static final VarHandle DX12_CAMERA_PROJECTION_VH;

    static {
        VarHandle vh = null;
        try {
            vh = MethodHandles.privateLookupIn(Camera.class, MethodHandles.lookup())
                    .findVarHandle(Camera.class, "projection", Projection.class);
        } catch (Throwable ignored) {
            // Leave null; caller falls back to default near/far planes.
        }
        DX12_CAMERA_PROJECTION_VH = vh;
    }

    @Inject(method = "renderGroup", at = @At("HEAD"), remap = false)
    private void dx12_renderGpuTerrainOpaque(
            ChunkSectionLayerGroup group,
            RenderPass renderPass,
            GpuSampler sampler,
            GpuTextureView textureView,
            boolean oit,
            CallbackInfo ci) {
        if (group != ChunkSectionLayerGroup.OPAQUE && group != ChunkSectionLayerGroup.TRANSLUCENT) {
            return;
        }
        final boolean isTranslucent = (group == ChunkSectionLayerGroup.TRANSLUCENT);
        if (isTranslucent) {
            if (IrisGbufferRuntime.isActive()) {
                IrisGbufferRuntime.onBeforeTranslucent();
            }
            if (!GpuTerrainConfig.shouldUseGpuWater()) {
                return;
            }
        }
        try {
            GpuTerrainManager mgr = GpuTerrainManager.getInstance();
            if (isTranslucent) {
                if (!mgr.isActive()) {
                    return;
                }
            } else if (!mgr.ensureInitialized() || !mgr.isActive()) {
                return;
            }
            if (!(textureView instanceof Dx12GpuTextureView atlasView)) {
                return;
            }
            Minecraft mc = Minecraft.getInstance();
            if (mc == null || mc.gameRenderer == null) {
                return;
            }
            RenderTarget rt = mc.gameRenderer.mainRenderTarget();
            if (rt == null || rt.width <= 0 || rt.height <= 0) {
                return;
            }
            GpuTextureView lightmapView = mc.gameRenderer.lightmap();
            GpuTexture colorTex = rt.getColorTexture();
            GpuTexture depthTex = rt.getDepthTexture();
            if (!(lightmapView instanceof Dx12GpuTextureView dx12Lm)
                    || !(colorTex instanceof Dx12GpuTexture dx12Color)
                    || !(depthTex instanceof Dx12GpuTexture dx12Depth)) {
                return;
            }
            long atlasHandle = atlasView.handle();
            long lightmapHandle = dx12Lm.handle();
            long colorHandle = dx12Color.handle();
            long depthHandle = dx12Depth.handle();
            long samplerHandle = (sampler instanceof Dx12GpuSampler dx12Sampler) ? dx12Sampler.handle() : 0L;
            if (atlasHandle == 0L || lightmapHandle == 0L || colorHandle == 0L || depthHandle == 0L) {
                return;
            }

            Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
            if (encoder == null) {
                return;
            }
            long cmdCtx = encoder.dx12NativeHandle();
            if (cmdCtx == 0L) {
                return;
            }
            if (encoder.dx12HasActiveRenderPass()) {
                if (!GpuTerrainPrePass.isCulledThisFrame()) {
                    return;
                }
                if (isTranslucent) {
                    if (Dx12RenderProf.ENABLED) {
                        Dx12RenderProf.begin(Dx12RenderProf.TRANSLUCENT_RENDER);
                    }
                    try {
                        mgr.renderTranslucent(cmdCtx,
                                atlasHandle, lightmapHandle, samplerHandle,
                                true, false, rt.width, rt.height);
                    } finally {
                        encoder.dx12InvalidateActivePassState();
                        if (Dx12RenderProf.ENABLED) {
                            Dx12RenderProf.end(Dx12RenderProf.TRANSLUCENT_RENDER);
                        }
                    }
                } else {
                    try {
                        mgr.renderSolidAndCutout(cmdCtx,
                                atlasHandle, lightmapHandle, samplerHandle,
                                true, false, rt.width, rt.height);
                    } finally {
                        encoder.dx12InvalidateActivePassState();
                    }
                }
                return;
            }
            encoder.dx12EnsureListOpen();

            if (isTranslucent) {
                // Opaque terrain pass already built Hi-Z and ran cull + translucent sort.
                if (Dx12StickyPass.ensure(encoder, colorHandle, depthHandle, rt.width, rt.height)) {
                    if (Dx12RenderProf.ENABLED) {
                        Dx12RenderProf.begin(Dx12RenderProf.TRANSLUCENT_RENDER);
                    }
                    try {
                        mgr.renderTranslucent(cmdCtx,
                                atlasHandle, lightmapHandle, samplerHandle,
                                true, false, rt.width, rt.height);
                    } catch (Throwable t) {
                        Dx12StickyPass.flushIfOpen(encoder);
                        throw t;
                    } finally {
                        if (Dx12RenderProf.ENABLED) {
                            Dx12RenderProf.end(Dx12RenderProf.TRANSLUCENT_RENDER);
                        }
                    }
                }
                return;
            }

            Camera camera = mc.gameRenderer.mainCamera();
            if (camera == null) {
                return;
            }
            Vec3 camPos = camera.position();
            ActiveLevelProjection.computeViewProj(camera, DX12_VIEW_PROJ);

            float nearPlane = Camera.PROJECTION_Z_NEAR;
            float farPlane = 1000.0f;
            Projection proj = dx12_getCameraProjection(camera);
            if (proj != null) {
                nearPlane = proj.zNear();
                farPlane = proj.zFar();
            }

            // Note: MC 26.2 stores computed fog params inside GameRenderer.fogRenderer's GPU
            // MappableRingBuffer (no CPU-side getter on FogRenderer/GameRenderer). Leave fog
            // disabled (0.0f) here to avoid redundant FogRenderer.setupFog() CPU recomputation.
            // Coalesce shared draw-heap bind and pending entity/item uploads outside the RP.
            // Skip redundant terrain flush (already flushed in beginPrepareFrame()) and pass
            // depth=0/maxSections=0 so flushAndCull() sets frame uniforms before Hi-Z and cull.
            float fogEnd = GpuTerrainFogState.isFogCullAllowed() ? GpuTerrainFogState.getEffectiveFogEnd() : 0.0f;
            Dx12StickyPass.flushIfOpen(encoder);
            Dx12FrameGraph.runPrologueIfNeeded(encoder, 0L, 0, 0, 0, false);
            boolean culled = mgr.flushAndCull(
                    cmdCtx,
                    DX12_VIEW_PROJ,
                    camPos.x, camPos.y, camPos.z,
                    nearPlane, farPlane,
                    0.0f, 0.0f, 0.0f, 0.0f,
                    0.0f, fogEnd,
                    depthHandle,
                    false,
                    rt.width, rt.height);
            if (culled) {
                // ChunkSectionsToRender.renderGroup runs after skyPass so color/depth are already cleared (LOAD=0).
                // Keep flushAndCull above OUTSIDE the render pass (uploads/Hi-Z/cull compute need non-RP state).
                if (mgr.needsTwoPhaseHiZ()) {
                    try {
                        if (!Dx12StickyPass.ensure(encoder, colorHandle, depthHandle, rt.width, rt.height)) {
                            return;
                        }
                        mgr.renderPhase1Solid(cmdCtx,
                                atlasHandle, lightmapHandle, samplerHandle,
                                true, false, rt.width, rt.height);
                        Dx12StickyPass.flushIfOpen(encoder);
                        mgr.buildHiZAfterPhase1(cmdCtx, depthHandle, rt.width, rt.height);
                        if (Dx12StickyPass.ensure(encoder, colorHandle, depthHandle, rt.width, rt.height)) {
                            mgr.renderPhase2SolidAndCutout(cmdCtx,
                                    atlasHandle, lightmapHandle, samplerHandle,
                                    true, false, rt.width, rt.height);
                        }
                    } catch (Throwable t) {
                        Dx12StickyPass.flushIfOpen(encoder);
                        throw t;
                    }
                } else if (Dx12StickyPass.ensure(encoder, colorHandle, depthHandle, rt.width, rt.height)) {
                    try {
                        mgr.renderSolidAndCutout(cmdCtx,
                                atlasHandle, lightmapHandle, samplerHandle,
                                true, false, rt.width, rt.height);
                    } catch (Throwable t) {
                        Dx12StickyPass.flushIfOpen(encoder);
                        throw t;
                    }
                }
            }
        } catch (Throwable t) {
            System.err.println("[dx12-terrain] renderGroup hook error: " + t);
        }
    }

    @Unique
    private static Projection dx12_getCameraProjection(Camera camera) {
        VarHandle vh = DX12_CAMERA_PROJECTION_VH;
        if (vh == null) {
            return null;
        }
        return (Projection) vh.get(camera);
    }
}
