package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.xgdt.dx12.terrain.DirectTerrainMesher;
import com.xgdt.dx12.terrain.GpuTerrainConfig;
import com.xgdt.dx12.terrain.GpuTerrainManager;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Feeds compiled section {@code SOLID}, {@code CUTOUT}, and (when enabled) {@code TRANSLUCENT}
 * meshes into {@link GpuTerrainManager} and drops removed sections when
 * {@code RenderSection#reset()} runs.
 */
@Mixin(targets = "net.minecraft.client.renderer.chunk.SectionRenderDispatcher$RenderSection")
public abstract class SectionRenderDispatcherGpuTerrainMixin {
    @Shadow
    private volatile long sectionNode;

    @org.spongepowered.asm.mixin.Unique
    private static final Logger DX12_DROP_LOGGER = LoggerFactory.getLogger("gl4dx12");
    @org.spongepowered.asm.mixin.Unique
    private static final AtomicBoolean DX12_LOGGED_DROP_ERROR = new AtomicBoolean();

    @Inject(method = "reset", at = @At("RETURN"), remap = false)
    private void dx12_gpuTerrainDropSection(CallbackInfo ci) {
        try {
            GpuTerrainManager.getInstance().removeSection(this.sectionNode);
        } catch (Throwable t) {
            if (DX12_LOGGED_DROP_ERROR.compareAndSet(false, true)) {
                DX12_DROP_LOGGER.warn("GpuTerrainManager.removeSection failed during RenderSection.reset (further errors suppressed)", t);
            }
        }
    }

    @Mixin(targets = "net.minecraft.client.renderer.chunk.SectionRenderDispatcher$RenderSection$CompileTask")
    public abstract static class CompileTaskMixin {
        @org.spongepowered.asm.mixin.Unique
        private static final Logger DX12_CAPTURE_LOGGER = LoggerFactory.getLogger("gl4dx12");
        @org.spongepowered.asm.mixin.Unique
        private static final AtomicBoolean DX12_LOGGED_CAPTURE_ERROR = new AtomicBoolean();
        @Redirect(
                method = "doTask",
                at = @At(
                        value = "INVOKE",
                        target = "Lnet/minecraft/client/renderer/chunk/SectionCompiler;compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;"),
                remap = false)
        private SectionCompiler.Results dx12_captureGpuTerrain(
                SectionCompiler compiler,
                SectionPos sectionPos,
                RenderSectionRegion region,
                VertexSorting vertexSorting,
                SectionBufferBuilderPack buffers) {
            GpuTerrainManager mgr = GpuTerrainManager.getInstance();
            // Fast path: 1-pass direct meshing skips BufferBuilder, MeshData, and
            // GpuTerrainVertexPacker completely while preserving visibilitySet & blockEntities.
            if (DirectTerrainMesher.isEnabled()) {
                SectionCompiler.Results directResults =
                        DirectTerrainMesher.tryCompileDirect(compiler, sectionPos, region, mgr);
                if (directResults != null) {
                    return directResults;
                }
            }

            SectionCompiler.Results results = compiler.compile(sectionPos, region, vertexSorting, buffers);
            try {
                long node = sectionPos.asLong();
                if (results.renderedLayers.isEmpty()) {
                    mgr.removeSection(node);
                    return results;
                }
                // Gate on config (not mgr.isActive()) so chunks compiled during initial world
                // load are queued before the first renderGroup() frame initializes the native engine.
                if (!GpuTerrainConfig.shouldUploadGpuTerrain()) {
                    return results;
                }

                MeshData solid = results.renderedLayers.get(ChunkSectionLayer.SOLID);
                MeshData cutout = results.renderedLayers.get(ChunkSectionLayer.CUTOUT);
                MeshData translucent = results.renderedLayers.get(ChunkSectionLayer.TRANSLUCENT);
                // GpuTerrainVertexPacker only performs indexed absolute reads (no position/limit mutation).
                ByteBuffer solidVb = solid != null ? solid.vertexBuffer() : null;
                int solidVertCount = solid != null ? solid.drawState().vertexCount() : 0;
                ByteBuffer cutoutVb = cutout != null ? cutout.vertexBuffer() : null;
                int cutoutVertCount = cutout != null ? cutout.drawState().vertexCount() : 0;
                boolean hasTranslucent = results.renderedLayers.containsKey(ChunkSectionLayer.TRANSLUCENT);
                boolean gpuWater = GpuTerrainConfig.shouldUseGpuWater();
                ByteBuffer translucentVb = (gpuWater && translucent != null) ? translucent.vertexBuffer() : null;
                int translucentVertCount = (gpuWater && translucent != null) ? translucent.drawState().vertexCount() : 0;

                int uploadMask = mgr.uploadSectionMask(
                        node,
                        sectionPos.x(), sectionPos.y(), sectionPos.z(),
                        solidVb, solidVertCount,
                        cutoutVb, cutoutVertCount,
                        hasTranslucent,
                        translucentVb, translucentVertCount);

                // For already-resident GPU sections, skip duplicate vanilla UberGpuBuffer
                // re-upload on dirty rebuilds (pistons/water/redstone farms). The previous
                // GPU mesh remains visible until the new upload lands, preventing holes.
                // Brand-new non-resident sections keep vanilla upload fallback so RTP/elytra
                // upload caps never cause invisible pop-in.
                if (uploadMask != 0 && GpuTerrainConfig.shouldSkipVanillaReupload()) {
                    int residentFlags = mgr.getResidentFlagsAsync(node);
                    if (residentFlags != 0) {
                        if ((uploadMask & GpuTerrainManager.UPLOAD_OPAQUE) != 0) {
                            if (solid != null) {
                                results.renderedLayers.remove(ChunkSectionLayer.SOLID);
                                solid.close();
                            }
                            if (cutout != null) {
                                results.renderedLayers.remove(ChunkSectionLayer.CUTOUT);
                                cutout.close();
                            }
                        }
                        if (hasTranslucent
                                && (uploadMask & GpuTerrainManager.UPLOAD_TRANSLUCENT) != 0
                                && (residentFlags & GpuTerrainManager.RESIDENT_TRANSLUCENT) != 0
                                && translucent != null) {
                            results.renderedLayers.remove(ChunkSectionLayer.TRANSLUCENT);
                            translucent.close();
                        }
                    }
                }
            } catch (Throwable t) {
                if (DX12_LOGGED_CAPTURE_ERROR.compareAndSet(false, true)) {
                    DX12_CAPTURE_LOGGER.warn("GPU terrain capture failed on section {}; falling back to vanilla upload (further errors suppressed)",
                            sectionPos, t);
                }
            }
            return results;
        }
    }
}
