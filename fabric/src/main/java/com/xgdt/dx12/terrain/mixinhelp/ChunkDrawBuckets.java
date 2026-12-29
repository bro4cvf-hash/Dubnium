package com.xgdt.dx12.terrain.mixinhelp;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.xgdt.dx12.dx12.Dx12RenderPassBackend;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

/**
 * Reusable per-layer draw bucket maps, vertex-stride cache, {@code ChunkSectionInfo} array,
 * and cached {@link Dx12RenderPassBackend.ChunkSectionDrawUploader} table for chunk preparation.
 */
final class ChunkDrawBuckets {

    private static final DynamicGpuData.ChunkSectionInfo[] EMPTY_SECTION_INFOS =
        new DynamicGpuData.ChunkSectionInfo[0];

    int[] vertexStrides;
    EnumMap<ChunkSectionLayer, Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>> drawGroups;
    EnumMap<ChunkSectionLayer, List<RenderPass.Draw<GpuBufferSlice[]>>> flatDrawGroups;
    Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] layerMaps;
    private ArrayList<DynamicGpuData.ChunkSectionInfo> sectionInfos;
    private DynamicGpuData.ChunkSectionInfo[] sectionInfoArray = EMPTY_SECTION_INFOS;

    @SuppressWarnings("unchecked")
    private BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader>[] uploaders =
        (BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader>[]) new BiConsumer[0];

    int[] ensureVertexStrides(ChunkSectionLayer[] layers, int layerCount) {
        int[] strides = this.vertexStrides;
        if (strides == null) {
            strides = new int[layerCount];
            for (int i = 0; i < layerCount; i++) {
                strides[i] = layers[i].pipeline(false).getVertexFormatBinding(0).getVertexSize();
            }
            this.vertexStrides = strides;
        }
        return strides;
    }

    Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] resetDrawGroups(
            ChunkSectionLayer[] layers, int layerCount) {
        EnumMap<ChunkSectionLayer, Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>> groups =
            this.drawGroups;
        Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] maps = this.layerMaps;
        if (groups == null || maps == null) {
            groups = new EnumMap<>(ChunkSectionLayer.class);
            EnumMap<ChunkSectionLayer, List<RenderPass.Draw<GpuBufferSlice[]>>> flat =
                new EnumMap<>(ChunkSectionLayer.class);
            @SuppressWarnings("unchecked")
            Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>[] created =
                new Int2ObjectOpenHashMap[layerCount];
            for (int i = 0; i < layerCount; i++) {
                Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>> map =
                    new Int2ObjectOpenHashMap<>();
                created[i] = map;
                groups.put(layers[i], map);
                flat.put(layers[i], new ArrayList<>());
            }
            this.drawGroups = groups;
            this.flatDrawGroups = flat;
            this.layerMaps = created;
            return created;
        }
        for (int i = 0; i < layerCount; i++) {
            ObjectIterator<List<RenderPass.Draw<GpuBufferSlice[]>>> it = maps[i].values().iterator();
            while (it.hasNext()) {
                it.next().clear();
            }
            this.flatDrawGroups.get(layers[i]).clear();
        }
        return maps;
    }

    EnumMap<ChunkSectionLayer, List<RenderPass.Draw<GpuBufferSlice[]>>> flattenDrawGroups(
            ChunkSectionLayer[] layers, int layerCount) {
        for (int i = 0; i < layerCount; i++) {
            List<RenderPass.Draw<GpuBufferSlice[]>> dest = this.flatDrawGroups.get(layers[i]);
            dest.clear();
            ObjectIterator<List<RenderPass.Draw<GpuBufferSlice[]>>> it = this.layerMaps[i].values().iterator();
            while (it.hasNext()) {
                List<RenderPass.Draw<GpuBufferSlice[]>> list = it.next();
                if (!list.isEmpty()) {
                    dest.addAll(list);
                }
            }
        }
        return this.flatDrawGroups;
    }

    ArrayList<DynamicGpuData.ChunkSectionInfo> resetSectionInfos(int visibleSize) {
        ArrayList<DynamicGpuData.ChunkSectionInfo> infos = this.sectionInfos;
        if (infos == null) {
            infos = new ArrayList<>(Math.max(64, visibleSize));
            this.sectionInfos = infos;
        } else {
            infos.clear();
        }
        return infos;
    }

    DynamicGpuData.ChunkSectionInfo[] copySectionInfos(
            ArrayList<DynamicGpuData.ChunkSectionInfo> infos) {
        final int infoCount = infos.size();
        if (infoCount == 0) {
            return EMPTY_SECTION_INFOS;
        }
        DynamicGpuData.ChunkSectionInfo[] infoArr = this.sectionInfoArray;
        if (infoArr.length != infoCount) {
            infoArr = new DynamicGpuData.ChunkSectionInfo[infoCount];
            this.sectionInfoArray = infoArr;
        }
        for (int i = 0; i < infoCount; i++) {
            infoArr[i] = infos.get(i);
        }
        return infoArr;
    }

    @SuppressWarnings("unchecked")
    BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader> getUploader(int idx) {
        BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader>[] arr = this.uploaders;
        if (idx >= arr.length) {
            int newLen = Math.max(256, Integer.highestOneBit(idx) << 1);
            arr = Arrays.copyOf(arr, newLen);
            this.uploaders = arr;
        }
        BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader> fn = arr[idx];
        if (fn == null) {
            fn = new Dx12RenderPassBackend.ChunkSectionDrawUploader(idx);
            arr[idx] = fn;
        }
        return fn;
    }
}
