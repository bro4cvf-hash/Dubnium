package com.xgdt.dx12.terrain.mixinhelp;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.xgdt.dx12.cull.UberAllocCache;
import com.xgdt.dx12.terrain.GpuTerrainManager;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Util;
import org.joml.Matrix4fc;

/**
 * Low-allocation fast path state for {@code LevelRenderer#prepareChunkRenders}.
 */
public final class PrepareChunkRendersState {

    private static final ChunkSectionLayer[] CACHED_LAYERS = ChunkSectionLayer.values();
    private static final ChunkSectionLayer SOLID_LAYER = ChunkSectionLayer.SOLID;
    private static final ChunkSectionLayer CUTOUT_LAYER = ChunkSectionLayer.CUTOUT;
    private static final ChunkSectionLayer TRANSLUCENT_LAYER = ChunkSectionLayer.TRANSLUCENT;

    private final ChunkDrawBuckets buckets = new ChunkDrawBuckets();
    private final ChunkUberBufferCache uberCache = new ChunkUberBufferCache();
    private final TlsfAllocator.Allocation[] allocScratch = new TlsfAllocator.Allocation[1];
    private boolean disabled;

    private int lastResidencyEpoch = -1;
    private int lastVisibleSize = -1;
    private boolean lastAllGpuResident;
    private SectionRenderDispatcher.RenderSection lastVisibleFirst;
    private SectionRenderDispatcher.RenderSection lastVisibleMid;
    private SectionRenderDispatcher.RenderSection lastVisibleLast;
    private long lastVisibleFirstNode;
    private long lastVisibleMidNode;
    private long lastVisibleLastNode;

    public ChunkSectionsToRender prepare(
            Matrix4fc modelViewMatrix, ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
            TextureManager textureManager, SectionRenderDispatcher dispatcher) {
        return prepare(modelViewMatrix, visibleSections, textureManager, dispatcher, 0L);
    }

    public ChunkSectionsToRender prepare(
            Matrix4fc modelViewMatrix, ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
            TextureManager textureManager, SectionRenderDispatcher dispatcher, long fadeMillis) {
        if (this.disabled) {
            return null;
        }
        try {
            final ChunkSectionLayer[] layers = CACHED_LAYERS;
            final int layerCount = layers.length;
            final int[] strides = this.buckets.ensureVertexStrides(layers, layerCount);
            final Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] maps =
                this.buckets.resetDrawGroups(layers, layerCount);
            final ArrayList<DynamicGpuData.ChunkSectionInfo> infos =
                this.buckets.resetSectionInfos(visibleSections.size());

            int maxIndicesRequired = 0;
            final GpuTextureView textureView =
                textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
            final int atlasWidth = textureView.getWidth(0);
            final int atlasHeight = textureView.getHeight(0);

            if (dispatcher != null) {
                maxIndicesRequired = this.collectSectionDraws(
                    visibleSections, dispatcher, layers, layerCount,
                    strides, maps, infos, fadeMillis
                );
            } else {
                this.resetSkipCache();
            }

            final DynamicGpuData.ChunkSectionInfo[] infoArr = this.buckets.copySectionInfos(infos);
            final GpuBufferSlice terrainUbo =
                RenderSystem.getDynamicUniforms().writeTerrainTransform(modelViewMatrix, atlasWidth, atlasHeight);
            final GpuBufferSlice[] chunkSectionSlices =
                RenderSystem.getDynamicUniforms().writeChunkSections(infoArr);
            return new ChunkSectionsToRender.DrawSeparate(
                terrainUbo, this.buckets.flattenDrawGroups(layers, layerCount), maxIndicesRequired, chunkSectionSlices
            );
        } catch (Throwable t) {
            this.disabled = true;
            System.err.println(
                "[dx12] prepareChunkRenders fast path disabled, falling back to vanilla: " + t
            );
            return null;
        }
    }

    private int collectSectionDraws(
            ObjectArrayList<SectionRenderDispatcher.RenderSection> visible,
            SectionRenderDispatcher dispatcher, ChunkSectionLayer[] layers, int layerCount, int[] strides,
            Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] maps,
            ArrayList<DynamicGpuData.ChunkSectionInfo> infos, long fadeMillis) {
        final int sectionCount = visible.size();
        final boolean useUberCache = this.uberCache.ensureCache(dispatcher, layers);
        final UberGpuBuffer<SectionMesh>[] cachedVBs = useUberCache ? this.uberCache.cachedVertexBuffers : null;
        final UberGpuBuffer<SectionMesh>[] cachedIBs = useUberCache ? this.uberCache.cachedIndexBuffers : null;
        final GpuTerrainManager gpuMgr = GpuTerrainManager.getInstance();
        final boolean gpuActive = gpuMgr.beginPrepareFrame();
        final boolean allKnownLayers = !gpuActive || hasOnlyKnownLayers(layers, layerCount);
        final int fullGpuMask = GpuTerrainManager.RESIDENT_OPAQUE | GpuTerrainManager.RESIDENT_TRANSLUCENT;
        final int residencyEpoch = gpuMgr.getResidencyEpoch();
        final boolean canTrackCache = gpuActive && allKnownLayers && sectionCount > 0;

        SectionRenderDispatcher.RenderSection visFirst = null;
        SectionRenderDispatcher.RenderSection visMid = null;
        SectionRenderDispatcher.RenderSection visLast = null;
        long visFirstNode = 0L;
        long visMidNode = 0L;
        long visLastNode = 0L;
        boolean skipFullScan = false;
        if (canTrackCache) {
            visFirst = visible.get(0);
            visMid = visible.get(sectionCount >>> 1);
            visLast = visible.get(sectionCount - 1);
            visFirstNode = visFirst.getSectionNode();
            visMidNode = visMid.getSectionNode();
            visLastNode = visLast.getSectionNode();
            skipFullScan = this.lastAllGpuResident
                && sectionCount == this.lastVisibleSize
                && residencyEpoch == this.lastResidencyEpoch
                && visFirst == this.lastVisibleFirst
                && visMid == this.lastVisibleMid
                && visLast == this.lastVisibleLast
                && visFirstNode == this.lastVisibleFirstNode
                && visMidNode == this.lastVisibleMidNode
                && visLastNode == this.lastVisibleLastNode;
        }
        if (skipFullScan) { return 0; }
        final boolean trackGraphVis = gpuActive && gpuMgr.isGraphCullEnabled();
        if (trackGraphVis) gpuMgr.beginGraphVis(); else gpuMgr.invalidateGraphVis();
        int maxIndicesRequired = 0;
        boolean dispatcherLocked = false;
        boolean allFullGpu = canTrackCache;
        try {
            final long now = Util.getMillis();
            for (int si = 0; si < sectionCount; si++) {
                final SectionRenderDispatcher.RenderSection section = visible.get(si);
                final int gpuMask = !gpuActive ? 0 : (trackGraphVis ? gpuMgr.getResidentMaskAndMarkGraphVis(section.getSectionNode()) : gpuMgr.getSectionResidentMask(section.getSectionNode()));
                if (allKnownLayers && gpuMask == fullGpuMask) {
                    continue;
                }
                allFullGpu = false;
                final SectionMesh mesh = section.getSectionMesh();
                if (!hasFallbackDraw(mesh, gpuMask, layers, layerCount)) {
                    continue;
                }
                if (!dispatcherLocked) {
                    dispatcher.lock();
                    dispatcherLocked = true;
                }
                maxIndicesRequired = this.collectSingleSection(
                    dispatcher, section, mesh, gpuMask, layers, layerCount,
                    cachedVBs, cachedIBs, strides, maps, infos, now, fadeMillis,
                    maxIndicesRequired
                );
            }
        } finally {
            if (dispatcherLocked) {
                dispatcher.unlock();
            }
            if (trackGraphVis) gpuMgr.finishGraphVis();
        }

        if (canTrackCache) {
            this.lastResidencyEpoch = residencyEpoch;
            this.lastVisibleSize = sectionCount;
            this.lastAllGpuResident = allFullGpu;
            this.lastVisibleFirst = visFirst;
            this.lastVisibleMid = visMid;
            this.lastVisibleLast = visLast;
            this.lastVisibleFirstNode = visFirstNode;
            this.lastVisibleMidNode = visMidNode;
            this.lastVisibleLastNode = visLastNode;
        } else {
            this.resetSkipCache();
        }
        return maxIndicesRequired;
    }

    private int collectSingleSection(
            SectionRenderDispatcher dispatcher, SectionRenderDispatcher.RenderSection section,
            SectionMesh mesh, int gpuMask, ChunkSectionLayer[] layers, int layerCount,
            UberGpuBuffer<SectionMesh>[] cachedVBs, UberGpuBuffer<SectionMesh>[] cachedIBs,
            int[] strides, Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] maps,
            ArrayList<DynamicGpuData.ChunkSectionInfo> infos, long now, long fadeMillis,
            int maxIndicesRequired) {
        final BlockPos origin = section.getRenderOrigin();
        int sectionInfoIdx = -1;

        for (int li = 0; li < layerCount; li++) {
            final ChunkSectionLayer layer = layers[li];
            if (isLayerGpuCovered(layer, gpuMask)) {
                continue;
            }
            final SectionMesh.SectionDraw draw = mesh.getSectionDraw(layer);
            if (draw == null) {
                continue;
            }
            final boolean hasCustomIndex = draw.hasCustomIndexBuffer();
            final GpuBuffer vertexBuffer;
            final long vertexOffset;
            final GpuBuffer indexBuffer;
            final long indexOffset;
            if (cachedVBs != null) {
                final UberAllocCache.Holder allocHolder =
                    (li < UberAllocCache.LAYER_COUNT && mesh instanceof UberAllocCache.Holder h) ? h : null;
                vertexBuffer = ChunkUberBufferCache.getVertexBuffer(
                    cachedVBs[li], mesh, allocHolder, li, this.allocScratch
                );
                if (vertexBuffer == null) {
                    continue;
                }
                vertexOffset = this.allocScratch[0].getOffsetFromHeap();
                if (hasCustomIndex) {
                    indexBuffer = ChunkUberBufferCache.getIndexBuffer(
                        cachedIBs[li], mesh, allocHolder, li, this.allocScratch
                    );
                    if (indexBuffer == null) {
                        continue;
                    }
                    indexOffset = this.allocScratch[0].getOffsetFromHeap();
                } else {
                    indexBuffer = null;
                    indexOffset = 0L;
                }
            } else {
                final SectionRenderDispatcher.RenderSectionBufferSlice slice =
                    dispatcher.getRenderSectionSlice(mesh, layer);
                if (slice == null || (hasCustomIndex && slice.indexBuffer() == null)) {
                    continue;
                }
                vertexBuffer = slice.vertexBuffer();
                vertexOffset = slice.vertexBufferOffset();
                indexBuffer = hasCustomIndex ? slice.indexBuffer() : null;
                indexOffset = hasCustomIndex ? slice.indexBufferOffset() : 0L;
            }

            if (sectionInfoIdx == -1) {
                sectionInfoIdx = infos.size();
                infos.add(new DynamicGpuData.ChunkSectionInfo(
                    origin.getX(), origin.getY(), origin.getZ(),
                    section.getVisibility(now, fadeMillis)
                ));
            }

            final boolean isTranslucent = (layer == TRANSLUCENT_LAYER);
            int key = 173;
            if (!isTranslucent) {
                key = 31 * key + vertexBuffer.hashCode();
            }

            final int indexCount = draw.indexCount();
            int firstIndex = 0;
            final IndexType indexType;
            if (!hasCustomIndex) {
                if (indexCount > maxIndicesRequired) {
                    maxIndicesRequired = indexCount;
                }
                indexType = null;
            } else {
                indexType = draw.indexType();
                if (!isTranslucent) {
                    key = 31 * key + indexBuffer.hashCode();
                    key = 31 * key + indexType.hashCode();
                }
                firstIndex = (int) (indexOffset / (long) indexType.bytes);
            }

            final int baseVertex = (int) (vertexOffset / (long) strides[li]);
            final Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>> bucketMap = maps[li];
            List<RenderPass.Draw<GpuBufferSlice[]>> bucket = bucketMap.get(key);
            if (bucket == null) {
                bucket = new ArrayList<>();
                bucketMap.put(key, bucket);
            }
            bucket.add(new RenderPass.Draw<>(
                0, vertexBuffer, indexBuffer, indexType, firstIndex, indexCount,
                baseVertex, this.buckets.getUploader(sectionInfoIdx)
            ));
        }
        return maxIndicesRequired;
    }

    private static boolean hasFallbackDraw(
            SectionMesh mesh, int gpuMask, ChunkSectionLayer[] layers, int layerCount) {
        for (int li = 0; li < layerCount; li++) {
            final ChunkSectionLayer layer = layers[li];
            if (!isLayerGpuCovered(layer, gpuMask) && mesh.getSectionDraw(layer) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLayerGpuCovered(ChunkSectionLayer layer, int gpuMask) {
        return gpuMask != 0 && (layer == SOLID_LAYER || layer == CUTOUT_LAYER
            || (layer == TRANSLUCENT_LAYER
                && (gpuMask & GpuTerrainManager.RESIDENT_TRANSLUCENT) != 0));
    }

    private static boolean hasOnlyKnownLayers(ChunkSectionLayer[] layers, int layerCount) {
        for (int li = 0; li < layerCount; li++) {
            final ChunkSectionLayer layer = layers[li];
            if (layer != SOLID_LAYER && layer != CUTOUT_LAYER && layer != TRANSLUCENT_LAYER) {
                return false;
            }
        }
        return true;
    }

    private void resetSkipCache() {
        this.lastAllGpuResident = false;
        this.lastVisibleSize = -1;
        this.lastVisibleFirst = null;
        this.lastVisibleMid = null;
        this.lastVisibleLast = null;
    }
}
