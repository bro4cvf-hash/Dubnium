package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.dx12.Dx12GpuBuffer;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.lod.LodRegionCache;
import com.xgdt.dx12.lod.LodVoxelMesher;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Voxel mesh selection state, cross-frame vertex buffer relayout, live inner chunk
 * refresh, and coverage tracking extracted from {@code Dx12LodRenderer}.
 */
public final class LodVoxelStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-lod");

    public final LodVoxelBuffers buffers = new LodVoxelBuffers();
    public final LodVoxelCull cull = new LodVoxelCull();

    public final List<LodMeshGpu> voxelDrawnGpu = new ArrayList<>();
    public final List<LodMeshGpu> voxelSelectedGpu = new ArrayList<>();
    public final List<LodMeshGpu> voxelOpaqueDraws = new ArrayList<>();
    public final List<LodMeshGpu> voxelGlassDraws = new ArrayList<>();
    public final IdentityHashMap<LodVoxelMesher.Mesh, Boolean> voxelCurrentMeshes =
        new IdentityHashMap<>();
    public final List<LodVoxelMesher.Mesh> voxelUploadScratch = new ArrayList<>();
    public final IdentityHashMap<LodVoxelMesher.Mesh, LodMeshGpu> voxelGpuByMesh =
        new IdentityHashMap<>();

    public boolean voxelRelayoutPending;
    private int voxelRelayoutSlot;
    private int voxelRelayoutCursor;
    private int voxelRelayoutUsed;
    private final List<LodMeshGpu> voxelRelayoutGpu = new ArrayList<>();
    private final IdentityHashMap<LodVoxelMesher.Mesh, Integer> voxelRelayoutOffsets =
        new IdentityHashMap<>();
    public long voxelRelayoutCount;

    public int voxelFaceCount;
    public int voxelOpaqueFaces;
    public int voxelBuiltCompleted = -1;
    public int voxelBuiltRadius = -1;
    public int voxelBuiltChunkX = Integer.MIN_VALUE;
    public int voxelBuiltChunkZ = Integer.MIN_VALUE;
    public int voxelFrames;
    private int liveInnerCursor;
    public float voxelCoverRadius;
    public float voxelFogRadius;
    public long voxelFogHoldUntilNanos;
    public int voxelDrawnOuterRing;
    public int voxelDrawnFarOuterRing;
    public int voxelRequestRing;
    public int voxelFarRequestRing;
    public int voxelDrawnRadius;
    public int voxelBuiltGeneration;
    public int voxelDrawnCenterX;
    public int voxelDrawnCenterZ;
    public int voxelMinBlockX = 1;
    public int voxelMaxBlockX = 0;
    public int voxelMinBlockZ = 1;
    public int voxelMaxBlockZ = 0;
    public LodVoxelMesher.Mesh[] voxelMeshScratch = new LodVoxelMesher.Mesh[0];
    public LodVoxelMesher.Mesh[] voxelDrawnMeshes = new LodVoxelMesher.Mesh[0];
    public int voxelDrawnMeshCount;
    public long lastVoxelRetryNanos;

    public LodMeshGpu voxelGpuFor(LodVoxelMesher.Mesh mesh,
                                  double minX, double minZ, double maxX, double maxZ) {
        LodMeshGpu gpu = this.voxelGpuByMesh.get(mesh);
        if (gpu == null) {
            gpu = new LodMeshGpu(mesh, 0, 0,
                mesh.opaqueFaces(), mesh.waterFaces(), mesh.glassFaces(), mesh.paneFaces(),
                true, minX, mesh.minY(), minZ, maxX, mesh.maxY(), maxZ);
            this.voxelGpuByMesh.put(mesh, gpu);
        }
        return gpu;
    }

    public void sortDrawnGpuFrontToBack() {
        double cx = this.voxelDrawnCenterX;
        double cz = this.voxelDrawnCenterZ;
        this.voxelDrawnGpu.sort((a, b) -> Double.compare(
            LodMeshGpu.centerDist2(a, cx, cz), LodMeshGpu.centerDist2(b, cx, cz)));
    }

    public void beginVoxelRelayout() {
        this.voxelRelayoutGpu.clear();
        this.voxelRelayoutGpu.addAll(this.voxelSelectedGpu);
        this.voxelRelayoutOffsets.clear();
        int used = 0;
        for (LodMeshGpu gpu : this.voxelRelayoutGpu) {
            int verts = gpu.mesh.faces() * 4;
            this.voxelRelayoutOffsets.put(gpu.mesh, used);
            used += verts;
        }
        this.voxelRelayoutUsed = used;
        this.voxelRelayoutCursor = 0;
        this.voxelRelayoutSlot = (this.buffers.vertexSlot + 1) % LodRenderConstants.VOXEL_VERTEX_SLOTS;
        this.voxelRelayoutPending = true;
        this.voxelRelayoutCount++;
    }

    public boolean advanceVoxelRelayout(long ctx) {
        int slot = this.voxelRelayoutSlot;
        try {
            this.buffers.ensureVoxelBuffers(ctx, slot, this.voxelRelayoutUsed, 0);
            Dx12GpuBuffer target = this.buffers.vertexBuffers[slot];
            long budget = LodRenderConstants.VOXEL_RELAYOUT_BYTES_PER_FRAME;
            long written = 0;
            while (this.voxelRelayoutCursor < this.voxelRelayoutGpu.size() && written < budget) {
                LodMeshGpu gpu = this.voxelRelayoutGpu.get(this.voxelRelayoutCursor++);
                int at = this.voxelRelayoutOffsets.get(gpu.mesh);
                int bytes = this.buffers.stageVoxelMesh(gpu.mesh, at);
                if (bytes > 0) {
                    Dx12Native.dx12CopyBuffer(ctx, this.buffers.vertexStaging.handle(),
                        (long) at * LodRenderConstants.VOXEL_VERTEX_STRIDE, target.handle(),
                        (long) at * LodRenderConstants.VOXEL_VERTEX_STRIDE, bytes);
                    written += bytes;
                }
            }
            if (this.voxelRelayoutCursor < this.voxelRelayoutGpu.size()) {
                return true;
            }
            for (LodMeshGpu gpu : this.voxelRelayoutGpu) {
                int at = this.voxelRelayoutOffsets.get(gpu.mesh);
                gpu.opaqueOffset = at;
                gpu.waterOffset = at + gpu.opaqueFaces * 4;
            }
            this.buffers.meshOffsets.clear();
            this.buffers.meshOffsets.putAll(this.voxelRelayoutOffsets);
            this.buffers.vertexSlot = slot;
            this.buffers.persistentUsed = this.voxelRelayoutUsed;
            this.buffers.freeRanges.clear();
            this.voxelUploadScratch.clear();
            this.voxelDrawnGpu.clear();
            this.voxelDrawnGpu.addAll(this.voxelRelayoutGpu);
            this.voxelRelayoutPending = false;
            this.voxelRelayoutGpu.clear();
            this.voxelRelayoutOffsets.clear();
            this.cull.rebuildVoxelCullEntries(this.voxelDrawnGpu);
            return false;
        } catch (Throwable t) {
            LOGGER.error("[lod] 顶点缓冲重排失败，保留旧几何", t);
            this.voxelRelayoutPending = false;
            this.voxelRelayoutGpu.clear();
            this.voxelRelayoutOffsets.clear();
            return false;
        }
    }

    public boolean voxelRectContains(int blockX, int blockZ) {
        return this.voxelMaxBlockX > this.voxelMinBlockX
            && this.voxelMaxBlockZ > this.voxelMinBlockZ
            && blockX >= this.voxelMinBlockX && blockX < this.voxelMaxBlockX
            && blockZ >= this.voxelMinBlockZ && blockZ < this.voxelMaxBlockZ;
    }

    public void clearVoxelCover() {
        this.voxelRelayoutPending = false;
        this.voxelRelayoutGpu.clear();
        this.voxelRelayoutOffsets.clear();
        this.voxelFaceCount = 0;
        this.voxelOpaqueFaces = 0;
        this.voxelDrawnMeshCount = 0;
        this.voxelDrawnGpu.clear();
        this.voxelSelectedGpu.clear();
        this.buffers.meshOffsets.clear();
        this.buffers.freeRanges.clear();
        this.voxelUploadScratch.clear();
        this.voxelCurrentMeshes.clear();
        this.voxelGpuByMesh.clear();
        this.buffers.persistentUsed = 0;
        this.voxelCoverRadius = 0.0f;
        this.voxelFogRadius = 0.0f;
        this.voxelDrawnOuterRing = 0;
        this.voxelDrawnFarOuterRing = 0;
        this.voxelRequestRing = 0;
        this.voxelFarRequestRing = 0;
        this.voxelDrawnRadius = 0;
        this.voxelDrawnCenterX = 0;
        this.voxelDrawnCenterZ = 0;
        this.voxelMinBlockX = 1;
        this.voxelMaxBlockX = 0;
        this.voxelMinBlockZ = 1;
        this.voxelMaxBlockZ = 0;
        this.cull.voxelCullEntryCount = 0;
    }

    public void refreshLiveInnerChunks(ClientLevel level, int cameraChunkX, int cameraChunkZ,
                                       int renderDistance) {
        if (renderDistance <= 0) {
            return;
        }
        boolean fullSquare = renderDistance <= 4;
        int side = 2 * renderDistance + 1;
        int perimeter = fullSquare ? side * side : 8 * renderDistance;
        LodRegionCache cache = LodRegionCache.getInstance();
        for (int n = 0; n < perimeter; n++) {
            int index = (this.liveInnerCursor + n) % perimeter;
            int dx;
            int dz;
            if (fullSquare) {
                dx = index % side - renderDistance;
                dz = index / side - renderDistance;
            } else {
                dx = ringDx(index, renderDistance);
                dz = ringDz(index, renderDistance);
            }
            int chunkX = cameraChunkX + dx;
            int chunkZ = cameraChunkZ + dz;
            LevelChunk chunk = level.getChunkSource()
                .getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
            if (chunk == null) {
                continue;
            }
            if (cache.liveVoxel(chunkX, chunkZ) != null) {
                continue;
            }
            cache.putLive(chunkX, chunkZ, cache.buildLiveVoxel(chunk));
            this.liveInnerCursor = (index + 1) % perimeter;
            return;
        }
        this.liveInnerCursor = (this.liveInnerCursor + 1) % perimeter;
    }

    public static int ringDx(int index, int rd) {
        int edge = index / (2 * rd);
        int t = index % (2 * rd);
        return switch (edge) {
            case 0 -> -rd + t;
            case 1 -> rd;
            case 2 -> rd - t;
            default -> -rd;
        };
    }

    public static int ringDz(int index, int rd) {
        int edge = index / (2 * rd);
        int t = index % (2 * rd);
        return switch (edge) {
            case 0 -> -rd;
            case 1 -> -rd + t;
            case 2 -> rd;
            default -> rd - t;
        };
    }

    public static int voxelShiftForRing(int ringRadius, int quality) {
        int full;
        int medium;
        int coarse;
        if (quality >= 2) {
            full = LodRenderConstants.VOXEL_NEAR_RADIUS_HQ;
            medium = LodRenderConstants.VOXEL_NEAR_RADIUS_HQ;
            coarse = LodRenderConstants.VOXEL_NEAR_RADIUS_HQ;
        } else if (quality == 1) {
            full = 448;
            medium = 576;
            coarse = LodRenderConstants.VOXEL_RADIUS_BLOCKS;
        } else {
            full = LodRenderConstants.VOXEL_FULL_DETAIL_RADIUS
                + LodRenderConstants.VOXEL_TRANSITION_WIDTH;
            medium = LodRenderConstants.VOXEL_MEDIUM_DETAIL_RADIUS;
            coarse = LodRenderConstants.VOXEL_COARSE_DETAIL_RADIUS;
        }
        if (ringRadius <= full) {
            return 0;
        }
        if (ringRadius <= medium) {
            return 1;
        }
        if (ringRadius <= coarse) {
            return 2;
        }
        return 3;
    }
}
