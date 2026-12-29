package com.xgdt.dx12.terrain.mixinhelp;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import com.xgdt.dx12.cull.UberAllocCache;
import java.lang.reflect.Field;
import java.util.Map;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

/**
 * Caches reflection access to {@code SectionRenderDispatcher.chunkUberBuffers} and
 * resolves vertex/index buffer slices for {@link PrepareChunkRendersState}.
 */
public final class ChunkUberBufferCache {

    private static Field chunkUberBuffersField;
    private static Field uberVertexField;
    private static Field uberIndexField;
    private static boolean reflectionFailed;

    private SectionRenderDispatcher cachedDispatcher;
    UberGpuBuffer<SectionMesh>[] cachedVertexBuffers;
    UberGpuBuffer<SectionMesh>[] cachedIndexBuffers;

    @SuppressWarnings("unchecked")
    public boolean ensureCache(SectionRenderDispatcher dispatcher, ChunkSectionLayer[] layers) {
        if (reflectionFailed) {
            return false;
        }
        if (this.cachedDispatcher == dispatcher && this.cachedVertexBuffers != null) {
            return true;
        }
        try {
            Field mapField = chunkUberBuffersField;
            if (mapField == null) {
                mapField = SectionRenderDispatcher.class.getDeclaredField("chunkUberBuffers");
                mapField.setAccessible(true);
                chunkUberBuffersField = mapField;
            }
            final Map<ChunkSectionLayer, ?> map = (Map<ChunkSectionLayer, ?>) mapField.get(dispatcher);
            if (map == null || map.isEmpty()) {
                return false;
            }
            Field vField = uberVertexField;
            Field iField = uberIndexField;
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
                    uberVertexField = vField;
                    uberIndexField = iField;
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
            this.cachedVertexBuffers = vbs;
            this.cachedIndexBuffers = ibs;
            this.cachedDispatcher = dispatcher;
            return true;
        } catch (Throwable t) {
            reflectionFailed = true;
            this.cachedDispatcher = null;
            this.cachedVertexBuffers = null;
            this.cachedIndexBuffers = null;
            System.err.println(
                "[dx12] chunkUberBuffers cache disabled, falling back to getRenderSectionSlice: " + t
            );
            return false;
        }
    }

    static GpuBuffer getVertexBuffer(
            UberGpuBuffer<SectionMesh> vb,
            SectionMesh mesh,
            UberAllocCache.Holder allocHolder,
            int layerIdx,
            TlsfAllocator.Allocation[] outAlloc) {
        TlsfAllocator.Allocation vAlloc;
        if (allocHolder != null) {
            vAlloc = allocHolder.dx12_getAlloc(
                layerIdx, ((UberAllocCache.BufferHandle) vb).dx12_getBufId()
            );
            if (vAlloc == null) {
                vAlloc = vb.getAllocation(mesh);
            }
        } else {
            vAlloc = vb.getAllocation(mesh);
        }
        if (vAlloc == null) {
            outAlloc[0] = null;
            return null;
        }
        outAlloc[0] = vAlloc;
        return vb.getGpuBuffer(vAlloc);
    }

    static GpuBuffer getIndexBuffer(
            UberGpuBuffer<SectionMesh> ib,
            SectionMesh mesh,
            UberAllocCache.Holder allocHolder,
            int layerIdx,
            TlsfAllocator.Allocation[] outAlloc) {
        TlsfAllocator.Allocation iAlloc;
        if (allocHolder != null) {
            final int ibSlot = layerIdx + UberAllocCache.IB_SLOT_OFFSET;
            iAlloc = allocHolder.dx12_getAlloc(
                ibSlot, ((UberAllocCache.BufferHandle) ib).dx12_getBufId()
            );
            if (iAlloc == null) {
                iAlloc = ib.getAllocation(mesh);
            }
        } else {
            iAlloc = ib.getAllocation(mesh);
        }
        if (iAlloc == null) {
            outAlloc[0] = null;
            return null;
        }
        outAlloc[0] = iAlloc;
        return ib.getGpuBuffer(iAlloc);
    }
}
