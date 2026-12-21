package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import com.xgdt.dx12.cull.UberAllocCache;
import com.xgdt.dx12.dx12.Dx12RenderPassBackend;
import com.xgdt.dx12.terrain.GpuTerrainManager;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Util;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 8A: replaces {@link LevelRenderer#prepareChunkRenders} with a low-allocation fast path:
 * <ul>
 *   <li>Reuses persistent {@link EnumMap}, per-layer bucket maps/lists, and {@code ChunkSectionInfo} list.</li>
 *   <li>Short-circuits {@code mesh.getSectionDraw(layer) == null} before calling {@code getRenderSectionSlice}.</li>
 *   <li>Uses indexed iteration over {@code visibleSections} (no {@code listIterator}).</li>
 *   <li>Caches {@link ChunkSectionLayer} array, vertex strides, {@link Util#getMillis()}, and uniform upload lambdas.</li>
 *   <li>Passes {@code modelViewMatrix} directly without per-section {@code new Matrix4f(modelViewMatrix)}.</li>
 * </ul>
 * Falls back to vanilla if any unexpected error occurs.
 */
@Mixin(LevelRenderer.class)
public class LevelRendererPrepareChunkPerfMixin {
    @Shadow
    @Final
    private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;

    @Shadow
    @Final
    private TextureManager textureManager;

    @Shadow
    private SectionRenderDispatcher sectionRenderDispatcher;

    @Unique
    private static final ChunkSectionLayer[] DX12_CACHED_LAYERS = ChunkSectionLayer.values();

    @Unique
    private static final ChunkSectionLayer DX12_SOLID_LAYER = ChunkSectionLayer.SOLID;

    @Unique
    private static final ChunkSectionLayer DX12_CUTOUT_LAYER = ChunkSectionLayer.CUTOUT;

    @Unique
    private static final ChunkSectionLayer DX12_TRANSLUCENT_LAYER = ChunkSectionLayer.TRANSLUCENT;

    @Unique
    private static final DynamicUniforms.ChunkSectionInfo[] DX12_EMPTY_SECTION_INFOS =
            new DynamicUniforms.ChunkSectionInfo[0];

    @Unique
    private int[] dx12_vertexStrides;

    @Unique
    private EnumMap<ChunkSectionLayer, Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>> dx12_drawGroups;

    @Unique
    private Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] dx12_layerMaps;

    @Unique
    private ArrayList<DynamicUniforms.ChunkSectionInfo> dx12_sectionInfos;

    @Unique
    private DynamicUniforms.ChunkSectionInfo[] dx12_sectionInfoArray = DX12_EMPTY_SECTION_INFOS;

    @Unique
    @SuppressWarnings("unchecked")
    private BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader>[] dx12_uploaders =
            (BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader>[]) new BiConsumer[0];

    @Unique
    private boolean dx12_prepareFastPathDisabled;

    @Unique
    private static Field dx12_chunkUberBuffersField;

    @Unique
    private static Field dx12_uberVertexField;

    @Unique
    private static Field dx12_uberIndexField;

    @Unique
    private static boolean dx12_uberReflectionFailed;

    @Unique
    private SectionRenderDispatcher dx12_cachedDispatcher;

    @Unique
    private UberGpuBuffer<SectionMesh>[] dx12_cachedVertexBuffers;

    @Unique
    private UberGpuBuffer<SectionMesh>[] dx12_cachedIndexBuffers;

    @Unique
    private int dx12_lastResidencyEpoch = -1;

    @Unique
    private int dx12_lastVisibleSize = -1;

    @Unique
    private boolean dx12_lastAllGpuResident;

    @Unique
    private SectionRenderDispatcher.RenderSection dx12_lastVisibleFirst;

    @Unique
    private SectionRenderDispatcher.RenderSection dx12_lastVisibleMid;

    @Unique
    private SectionRenderDispatcher.RenderSection dx12_lastVisibleLast;

    @Unique
    private long dx12_lastVisibleFirstNode;

    @Unique
    private long dx12_lastVisibleMidNode;

    @Unique
    private long dx12_lastVisibleLastNode;

    @Inject(method = "prepareChunkRenders", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_prepareChunkRendersFast(
            Matrix4fc modelViewMatrix, CallbackInfoReturnable<ChunkSectionsToRender> cir) {
        if (this.dx12_prepareFastPathDisabled) {
            return;
        }
        try {
            final ChunkSectionLayer[] layers = DX12_CACHED_LAYERS;
            final int layerCount = layers.length;

            int[] vertexStrides = this.dx12_vertexStrides;
            if (vertexStrides == null) {
                vertexStrides = new int[layerCount];
                for (int i = 0; i < layerCount; i++) {
                    vertexStrides[i] = layers[i].pipeline().getVertexFormatBinding(0).getVertexSize();
                }
                this.dx12_vertexStrides = vertexStrides;
            }

            EnumMap<ChunkSectionLayer, Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>> drawGroups =
                    this.dx12_drawGroups;
            Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] layerMaps = this.dx12_layerMaps;
            if (drawGroups == null || layerMaps == null) {
                drawGroups = new EnumMap<>(ChunkSectionLayer.class);
                @SuppressWarnings("unchecked")
                Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] created =
                        new Int2ObjectOpenHashMap[layerCount];
                for (int i = 0; i < layerCount; i++) {
                    Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>> map =
                            new Int2ObjectOpenHashMap<>();
                    created[i] = map;
                    drawGroups.put(layers[i], map);
                }
                this.dx12_drawGroups = drawGroups;
                this.dx12_layerMaps = created;
                layerMaps = created;
            } else {
                for (int i = 0; i < layerCount; i++) {
                    Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>> map = layerMaps[i];
                    ObjectIterator<List<RenderPass.Draw<GpuBufferSlice[]>>> it = map.values().iterator();
                    while (it.hasNext()) {
                        it.next().clear();
                    }
                }
            }

            ArrayList<DynamicUniforms.ChunkSectionInfo> sectionInfos = this.dx12_sectionInfos;
            if (sectionInfos == null) {
                sectionInfos = new ArrayList<>(Math.max(64, this.visibleSections.size()));
                this.dx12_sectionInfos = sectionInfos;
            } else {
                sectionInfos.clear();
            }

            int maxIndicesRequired = 0;
            final GpuTextureView textureView =
                    this.textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
            final int atlasWidth = textureView.getWidth(0);
            final int atlasHeight = textureView.getHeight(0);

            final SectionRenderDispatcher dispatcher = this.sectionRenderDispatcher;
            if (dispatcher != null) {
                final ObjectArrayList<SectionRenderDispatcher.RenderSection> visible = this.visibleSections;
                final int sectionCount = visible.size();
                final boolean useUberCache = this.dx12_ensureUberCache(dispatcher, layers);
                final UberGpuBuffer<SectionMesh>[] cachedVBs = useUberCache ? this.dx12_cachedVertexBuffers : null;
                final UberGpuBuffer<SectionMesh>[] cachedIBs = useUberCache ? this.dx12_cachedIndexBuffers : null;
                final GpuTerrainManager gpuMgr = GpuTerrainManager.getInstance();
                final boolean gpuActive = gpuMgr.beginPrepareFrame();
                boolean allKnownLayers = true;
                if (gpuActive) {
                    for (int li = 0; li < layerCount; li++) {
                        final ChunkSectionLayer layer = layers[li];
                        if (layer != DX12_SOLID_LAYER
                                && layer != DX12_CUTOUT_LAYER
                                && layer != DX12_TRANSLUCENT_LAYER) {
                            allKnownLayers = false;
                            break;
                        }
                    }
                }
                final int fullGpuMask =
                        GpuTerrainManager.RESIDENT_OPAQUE | GpuTerrainManager.RESIDENT_TRANSLUCENT;
                final int residencyEpoch = gpuMgr.getResidencyEpoch();
                final boolean canTrackCache = gpuActive && allKnownLayers && sectionCount > 0;
                final SectionRenderDispatcher.RenderSection visFirst;
                final SectionRenderDispatcher.RenderSection visMid;
                final SectionRenderDispatcher.RenderSection visLast;
                final long visFirstNode;
                final long visMidNode;
                final long visLastNode;
                final boolean skipFullScan;
                if (canTrackCache) {
                    visFirst = visible.get(0);
                    visMid = visible.get(sectionCount >>> 1);
                    visLast = visible.get(sectionCount - 1);
                    visFirstNode = visFirst.getSectionNode();
                    visMidNode = visMid.getSectionNode();
                    visLastNode = visLast.getSectionNode();
                    skipFullScan = this.dx12_lastAllGpuResident
                            && sectionCount == this.dx12_lastVisibleSize
                            && residencyEpoch == this.dx12_lastResidencyEpoch
                            && visFirst == this.dx12_lastVisibleFirst
                            && visMid == this.dx12_lastVisibleMid
                            && visLast == this.dx12_lastVisibleLast
                            && visFirstNode == this.dx12_lastVisibleFirstNode
                            && visMidNode == this.dx12_lastVisibleMidNode
                            && visLastNode == this.dx12_lastVisibleLastNode;
                } else {
                    visFirst = null;
                    visMid = null;
                    visLast = null;
                    visFirstNode = 0L;
                    visMidNode = 0L;
                    visLastNode = 0L;
                    skipFullScan = false;
                }

                if (!skipFullScan) {
                    boolean dispatcherLocked = false;
                    try {
                        final long now = Util.getMillis();
                        for (int si = 0; si < sectionCount; si++) {
                            final SectionRenderDispatcher.RenderSection section = visible.get(si);
                            final int gpuMask = gpuActive ? gpuMgr.getSectionResidentMask(section.getSectionNode()) : 0;
                            if (allKnownLayers && gpuMask == fullGpuMask) {
                                continue;
                            }
                            if (!dispatcherLocked) {
                                dispatcher.lock();
                                dispatcherLocked = true;
                            }
                            final SectionMesh mesh = section.getSectionMesh();
                            final BlockPos origin = section.getRenderOrigin();
                            int sectionInfoIdx = -1;

                            for (int li = 0; li < layerCount; li++) {
                                final ChunkSectionLayer layer = layers[li];
                                if (gpuMask != 0 && (layer == DX12_SOLID_LAYER || layer == DX12_CUTOUT_LAYER
                                        || (layer == DX12_TRANSLUCENT_LAYER
                                                && (gpuMask & GpuTerrainManager.RESIDENT_TRANSLUCENT) != 0))) {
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
                                    final UberGpuBuffer<SectionMesh> vb = cachedVBs[li];
                                    final UberAllocCache.Holder allocHolder =
                                            (li < UberAllocCache.LAYER_COUNT && mesh instanceof UberAllocCache.Holder h)
                                                    ? h
                                                    : null;
                                    TlsfAllocator.Allocation vAlloc;
                                    if (allocHolder != null) {
                                        vAlloc = allocHolder.dx12_getAlloc(
                                                li, ((UberAllocCache.BufferHandle) vb).dx12_getBufId());
                                        if (vAlloc == null) {
                                            vAlloc = vb.getAllocation(mesh);
                                        }
                                    } else {
                                        vAlloc = vb.getAllocation(mesh);
                                    }
                                    if (vAlloc == null) {
                                        continue;
                                    }
                                    if (hasCustomIndex) {
                                        final UberGpuBuffer<SectionMesh> ib = cachedIBs[li];
                                        TlsfAllocator.Allocation iAlloc;
                                        if (allocHolder != null) {
                                            final int ibSlot = li + UberAllocCache.IB_SLOT_OFFSET;
                                            iAlloc = allocHolder.dx12_getAlloc(
                                                    ibSlot, ((UberAllocCache.BufferHandle) ib).dx12_getBufId());
                                            if (iAlloc == null) {
                                                iAlloc = ib.getAllocation(mesh);
                                            }
                                        } else {
                                            iAlloc = ib.getAllocation(mesh);
                                        }
                                        if (iAlloc == null) {
                                            continue;
                                        }
                                        indexBuffer = ib.getGpuBuffer(iAlloc);
                                        if (indexBuffer == null) {
                                            continue;
                                        }
                                        indexOffset = iAlloc.getOffsetFromHeap();
                                    } else {
                                        indexBuffer = null;
                                        indexOffset = 0L;
                                    }
                                    vertexBuffer = vb.getGpuBuffer(vAlloc);
                                    vertexOffset = vAlloc.getOffsetFromHeap();
                                } else {
                                    final SectionRenderDispatcher.RenderSectionBufferSlice slice =
                                            dispatcher.getRenderSectionSlice(mesh, layer);
                                    if (slice == null) {
                                        continue;
                                    }
                                    if (hasCustomIndex && slice.indexBuffer() == null) {
                                        continue;
                                    }
                                    vertexBuffer = slice.vertexBuffer();
                                    vertexOffset = slice.vertexBufferOffset();
                                    indexBuffer = hasCustomIndex ? slice.indexBuffer() : null;
                                    indexOffset = hasCustomIndex ? slice.indexBufferOffset() : 0L;
                                }

                                if (sectionInfoIdx == -1) {
                                    sectionInfoIdx = sectionInfos.size();
                                    sectionInfos.add(new DynamicUniforms.ChunkSectionInfo(
                                            modelViewMatrix,
                                            origin.getX(),
                                            origin.getY(),
                                            origin.getZ(),
                                            section.getVisibility(now),
                                            atlasWidth,
                                            atlasHeight));
                                }

                                final boolean isTranslucent = (layer == DX12_TRANSLUCENT_LAYER);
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

                                final int baseVertex = (int) (vertexOffset / (long) vertexStrides[li]);
                                final Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>> bucketMap =
                                        layerMaps[li];
                                List<RenderPass.Draw<GpuBufferSlice[]>> bucket = bucketMap.get(key);
                                if (bucket == null) {
                                    bucket = new ArrayList<>();
                                    bucketMap.put(key, bucket);
                                }
                                bucket.add(new RenderPass.Draw<>(
                                        0,
                                        vertexBuffer,
                                        indexBuffer,
                                        indexType,
                                        firstIndex,
                                        indexCount,
                                        baseVertex,
                                        this.dx12_getUploader(sectionInfoIdx)));
                            }
                        }
                    } finally {
                        if (dispatcherLocked) {
                            dispatcher.unlock();
                        }
                    }

                    if (canTrackCache) {
                        this.dx12_lastResidencyEpoch = residencyEpoch;
                        this.dx12_lastVisibleSize = sectionCount;
                        this.dx12_lastAllGpuResident = !dispatcherLocked;
                        this.dx12_lastVisibleFirst = visFirst;
                        this.dx12_lastVisibleMid = visMid;
                        this.dx12_lastVisibleLast = visLast;
                        this.dx12_lastVisibleFirstNode = visFirstNode;
                        this.dx12_lastVisibleMidNode = visMidNode;
                        this.dx12_lastVisibleLastNode = visLastNode;
                    } else {
                        this.dx12_lastAllGpuResident = false;
                        this.dx12_lastVisibleSize = -1;
                        this.dx12_lastVisibleFirst = null;
                        this.dx12_lastVisibleMid = null;
                        this.dx12_lastVisibleLast = null;
                    }
                }
            } else {
                this.dx12_lastAllGpuResident = false;
                this.dx12_lastVisibleSize = -1;
                this.dx12_lastVisibleFirst = null;
                this.dx12_lastVisibleMid = null;
                this.dx12_lastVisibleLast = null;
            }

            final int infoCount = sectionInfos.size();
            DynamicUniforms.ChunkSectionInfo[] infoArr;
            if (infoCount == 0) {
                infoArr = DX12_EMPTY_SECTION_INFOS;
            } else {
                infoArr = this.dx12_sectionInfoArray;
                if (infoArr.length != infoCount) {
                    infoArr = new DynamicUniforms.ChunkSectionInfo[infoCount];
                    this.dx12_sectionInfoArray = infoArr;
                }
                for (int i = 0; i < infoCount; i++) {
                    infoArr[i] = sectionInfos.get(i);
                }
            }
            final GpuBufferSlice[] chunkSectionSlices =
                    RenderSystem.getDynamicUniforms().writeChunkSections(infoArr);
            cir.setReturnValue(new ChunkSectionsToRender(
                    textureView, drawGroups, maxIndicesRequired, chunkSectionSlices));
        } catch (Throwable t) {
            this.dx12_prepareFastPathDisabled = true;
            System.err.println("[dx12] prepareChunkRenders fast path disabled, falling back to vanilla: " + t);
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private boolean dx12_ensureUberCache(SectionRenderDispatcher dispatcher, ChunkSectionLayer[] layers) {
        if (dx12_uberReflectionFailed) {
            return false;
        }
        if (this.dx12_cachedDispatcher == dispatcher && this.dx12_cachedVertexBuffers != null) {
            return true;
        }
        try {
            Field mapField = dx12_chunkUberBuffersField;
            if (mapField == null) {
                mapField = SectionRenderDispatcher.class.getDeclaredField("chunkUberBuffers");
                mapField.setAccessible(true);
                dx12_chunkUberBuffersField = mapField;
            }
            final Map<ChunkSectionLayer, ?> map = (Map<ChunkSectionLayer, ?>) mapField.get(dispatcher);
            if (map == null || map.isEmpty()) {
                return false;
            }
            Field vField = dx12_uberVertexField;
            Field iField = dx12_uberIndexField;
            final int layerCount = layers.length;
            final UberGpuBuffer<SectionMesh>[] vbs = new UberGpuBuffer[layerCount];
            final UberGpuBuffer<SectionMesh>[] ibs = new UberGpuBuffer[layerCount];
            for (int i = 0; i < layerCount; i++) {
                final Object uber = map.get(layers[i]);
                if (uber == null) {
                    return false;
                }
                if (vField == null) {
                    final Class<?> uberClass = uber.getClass();
                    vField = uberClass.getDeclaredField("vertexBuffer");
                    vField.setAccessible(true);
                    iField = uberClass.getDeclaredField("indexBuffer");
                    iField.setAccessible(true);
                    dx12_uberVertexField = vField;
                    dx12_uberIndexField = iField;
                }
                final UberGpuBuffer<SectionMesh> vb = (UberGpuBuffer<SectionMesh>) vField.get(uber);
                final UberGpuBuffer<SectionMesh> ib = (UberGpuBuffer<SectionMesh>) iField.get(uber);
                if (vb == null || ib == null) {
                    return false;
                }
                vbs[i] = vb;
                ibs[i] = ib;
                if (i < UberAllocCache.LAYER_COUNT) {
                    if (vb instanceof UberAllocCache.BufferHandle vh) {
                        vh.dx12_setSlot(i);
                    }
                    if (ib instanceof UberAllocCache.BufferHandle ih) {
                        ih.dx12_setSlot(i + UberAllocCache.IB_SLOT_OFFSET);
                    }
                }
            }
            this.dx12_cachedVertexBuffers = vbs;
            this.dx12_cachedIndexBuffers = ibs;
            this.dx12_cachedDispatcher = dispatcher;
            return true;
        } catch (Throwable t) {
            dx12_uberReflectionFailed = true;
            this.dx12_cachedDispatcher = null;
            this.dx12_cachedVertexBuffers = null;
            this.dx12_cachedIndexBuffers = null;
            System.err.println("[dx12] chunkUberBuffers cache disabled, falling back to getRenderSectionSlice: " + t);
            return false;
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader> dx12_getUploader(int idx) {
        BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader>[] arr = this.dx12_uploaders;
        if (idx >= arr.length) {
            int newLen = Math.max(256, Integer.highestOneBit(idx) << 1);
            arr = Arrays.copyOf(arr, newLen);
            this.dx12_uploaders = arr;
        }
        BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader> fn = arr[idx];
        if (fn == null) {
            fn = new Dx12RenderPassBackend.ChunkSectionDrawUploader(idx);
            arr[idx] = fn;
        }
        return fn;
    }
}
