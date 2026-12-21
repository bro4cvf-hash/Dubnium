package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.lod.LodVoxelMesher;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Commits a selected voxel mesh list into resident vertex buffers, triggers cross-frame
 * relayout when capacity is tight, updates coverage bounds, and rebuilds GPU cull entries.
 */
public final class LodVoxelCommit {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    private LodVoxelCommit() {
    }

    public static void commitSelection(LodVoxelStore store, long ctx, int count, int totalFaces,
                                       int outerRing, int farOuterRing,
                                       int camChunkX, int camChunkZ) {
        store.buffers.frameCounter++;
        store.voxelCurrentMeshes.clear();
        for (LodMeshGpu gpu : store.voxelSelectedGpu) {
            store.voxelCurrentMeshes.put(gpu.mesh, Boolean.TRUE);
        }
        for (var it = store.buffers.meshOffsets.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            if (store.voxelCurrentMeshes.containsKey(entry.getKey())) {
                continue;
            }
            store.buffers.freeVoxelRange(entry.getValue(), entry.getKey().faces() * 4);
            store.voxelGpuByMesh.remove(entry.getKey());
            it.remove();
        }
        int newVerts = 0;
        for (LodMeshGpu gpu : store.voxelSelectedGpu) {
            if (!store.buffers.meshOffsets.containsKey(gpu.mesh)) {
                newVerts += gpu.mesh.faces() * 4;
            }
        }
        store.voxelUploadScratch.clear();
        if (store.buffers.persistentUsed + newVerts > LodRenderConstants.VOXEL_MAX_VERTICES) {
            store.beginVoxelRelayout();
            return;
        }
        int totalOpaque = 0;
        int totalVertices = 0;
        for (LodMeshGpu gpu : store.voxelSelectedGpu) {
            int countVerts = gpu.mesh.faces() * 4;
            Integer offset = store.buffers.meshOffsets.get(gpu.mesh);
            if (offset == null) {
                int at = store.buffers.allocVoxelVertices(countVerts);
                if (at < 0) {
                    gpu.opaqueOffset = -1;
                    gpu.waterOffset = -1;
                    continue;
                }
                store.buffers.meshOffsets.put(gpu.mesh, at);
                store.voxelUploadScratch.add(gpu.mesh);
                offset = at;
            }
            gpu.opaqueOffset = offset;
            gpu.waterOffset = offset + gpu.opaqueFaces * 4;
            totalOpaque += gpu.opaqueFaces;
            totalVertices = Math.max(totalVertices, offset + countVerts);
        }
        try {
            int slot = store.buffers.vertexSlot;
            store.buffers.ensureVoxelBuffers(ctx, slot, totalVertices, totalFaces * 6);
            for (int i = 0; i < store.voxelUploadScratch.size(); i++) {
                LodVoxelMesher.Mesh mesh = store.voxelUploadScratch.get(i);
                int at = store.buffers.meshOffsets.get(mesh);
                int bytes = store.buffers.stageVoxelMesh(mesh, at);
                if (bytes > 0) {
                    Dx12Native.dx12CopyBuffer(ctx, store.buffers.vertexStaging.handle(),
                        (long) at * LodRenderConstants.VOXEL_VERTEX_STRIDE,
                        store.buffers.vertexBuffers[slot].handle(),
                        (long) at * LodRenderConstants.VOXEL_VERTEX_STRIDE, bytes);
                }
            }
        } catch (Throwable t) {
            LOGGER.error("[lod] 体素顶点缓冲创建失败，本帧保留上一份几何", t);
            return;
        }
        store.voxelDrawnGpu.clear();
        for (LodMeshGpu gpu : store.voxelSelectedGpu) {
            if (gpu.opaqueOffset >= 0) {
                store.voxelDrawnGpu.add(gpu);
            }
        }
        store.voxelFaceCount = totalFaces;
        store.voxelOpaqueFaces = totalOpaque;
        if (store.voxelDrawnMeshes.length < count) {
            store.voxelDrawnMeshes = Arrays.copyOf(store.voxelDrawnMeshes,
                Math.max(count, store.voxelDrawnMeshes.length * 2));
        }
        System.arraycopy(store.voxelMeshScratch, 0, store.voxelDrawnMeshes, 0, count);
        store.voxelDrawnMeshCount = count;
        store.voxelDrawnCenterX = camChunkX * 16;
        store.voxelDrawnCenterZ = camChunkZ * 16;
        int camSuperX = camChunkX >> 2;
        int camSuperZ = camChunkZ >> 2;
        int minChunkX = camChunkX - (outerRing - 1);
        int minChunkZ = camChunkZ - (outerRing - 1);
        int maxChunkX = camChunkX + outerRing;
        int maxChunkZ = camChunkZ + outerRing;
        if (farOuterRing > 0) {
            minChunkX = Math.min(minChunkX, (camSuperX - (farOuterRing - 1)) * 4);
            minChunkZ = Math.min(minChunkZ, (camSuperZ - (farOuterRing - 1)) * 4);
            maxChunkX = Math.max(maxChunkX, (camSuperX + farOuterRing) * 4);
            maxChunkZ = Math.max(maxChunkZ, (camSuperZ + farOuterRing) * 4);
        }
        store.voxelMinBlockX = minChunkX * 16;
        store.voxelMaxBlockX = maxChunkX * 16;
        store.voxelMinBlockZ = minChunkZ * 16;
        store.voxelMaxBlockZ = maxChunkZ * 16;
        store.sortDrawnGpuFrontToBack();
        store.cull.rebuildVoxelCullEntries(store.voxelDrawnGpu);
    }
}
