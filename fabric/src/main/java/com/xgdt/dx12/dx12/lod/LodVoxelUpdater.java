package com.xgdt.dx12.dx12.lod;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.lod.LodCoverage;
import com.xgdt.dx12.lod.LodFogRange;
import com.xgdt.dx12.lod.LodInnerCoverage;
import com.xgdt.dx12.lod.LodRegionCache;
import com.xgdt.dx12.lod.LodRingQuality;
import com.xgdt.dx12.lod.LodVoxelCache;
import com.xgdt.dx12.lod.LodVoxelMesher;
import java.util.Arrays;
import net.minecraft.util.Mth;

/**
 * Voxel ring selection and fog-range smoothing extracted from {@code Dx12LodRenderer}.
 */
public final class LodVoxelUpdater {
    private LodVoxelUpdater() {
    }

    public static void updateVoxelMesh(LodVoxelStore store, long ctx, int cameraBlockX,
                                       int cameraBlockZ, int voxelRadius, int renderDistance,
                                       int geomRadius, int minBuildY, int maxBuildY) {
        store.voxelFrames++;
        LodVoxelCache cache = LodVoxelCache.getInstance();
        cache.ensureAnchor(cameraBlockX, cameraBlockZ);
        int generation = cache.generation();
        if (generation != store.voxelBuiltGeneration) {
            float keepFog = store.voxelFogRadius;
            store.clearVoxelCover();
            store.voxelFogRadius = keepFog;
            store.voxelFogHoldUntilNanos = System.nanoTime() + LodRenderConstants.VOXEL_FOG_HOLD_NS;
            store.voxelBuiltGeneration = generation;
            store.voxelBuiltCompleted = -1;
            store.voxelBuiltRadius = -1;
            store.voxelBuiltChunkX = Integer.MIN_VALUE;
            store.voxelBuiltChunkZ = Integer.MIN_VALUE;
        }
        if (store.voxelRelayoutPending && store.advanceVoxelRelayout(ctx)) {
            return;
        }
        long nowNanos = System.nanoTime();
        int targetOuterRing = Math.max(1, voxelRadius >> 4);
        boolean retried = false;
        if (voxelRadius > 0 && cache.pendingCount() == 0
            && nowNanos - store.lastVoxelRetryNanos > LodRenderConstants.VOXEL_RETRY_INTERVAL_NS
            && (store.voxelDrawnOuterRing < targetOuterRing
                || store.voxelCoverRadius < voxelRadius - 16.0f)) {
            store.lastVoxelRetryNanos = nowNanos;
            cache.retryMissing();
            retried = true;
        }
        int completed = cache.completedCount();
        int snap = LodRenderConstants.VOXEL_CENTER_SNAP_CHUNKS;
        int camChunkX = Math.floorDiv(cameraBlockX >> 4, snap) * snap;
        int camChunkZ = Math.floorDiv(cameraBlockZ >> 4, snap) * snap;
        boolean moved = camChunkX != store.voxelBuiltChunkX || camChunkZ != store.voxelBuiltChunkZ;
        boolean stale = completed != store.voxelBuiltCompleted || voxelRadius != store.voxelBuiltRadius;
        boolean wantsMore = store.voxelRequestRing < Math.max(1, voxelRadius >> 4)
            || store.voxelFarRequestRing < Math.max(0, (geomRadius + 63) >> 6);
        if (!moved && !stale && !wantsMore && !retried) {
            return;
        }
        if (!moved && !retried && store.voxelBuiltCompleted >= 0
            && store.voxelFrames < LodRenderConstants.VOXEL_REBUILD_INTERVAL) {
            return;
        }
        store.voxelFrames = 0;
        store.voxelBuiltCompleted = completed;
        store.voxelBuiltRadius = voxelRadius;
        store.voxelBuiltChunkX = camChunkX;
        store.voxelBuiltChunkZ = camChunkZ;
        if (moved) {
            cache.retryMissing();
        }
        if (voxelRadius <= 0 || !LodRegionCache.getInstance().isAvailable()) {
            store.clearVoxelCover();
            return;
        }
        int chunkRadius = Math.max(1, voxelRadius >> 4);
        int nearSuperRadius = Math.max(1, chunkRadius >> 2);
        int cameraChunkX = cameraBlockX >> 4;
        int cameraChunkZ = cameraBlockZ >> 4;
        int quality = Mth.clamp(Dx12Config.getInstance().getLodQuality(), 0, 2);
        int maxFaces = (LodRenderConstants.VOXEL_MAX_VERTICES - 2_000_000) / 4;
        store.voxelSelectedGpu.clear();

        int[] nearRes = selectNearRings(store, cache, camChunkX, camChunkZ,
            cameraChunkX, cameraChunkZ, renderDistance, chunkRadius, quality, maxFaces, 0, 0);
        int count = nearRes[0];
        int totalFaces = nearRes[1];
        int outerRing = nearRes[2];

        int[] farRes = selectFarRings(store, cache, camChunkX, camChunkZ,
            geomRadius, nearSuperRadius, quality, maxFaces, count, totalFaces);
        count = farRes[0];
        totalFaces = farRes[1];
        int farOuterRing = farRes[2];

        store.voxelDrawnOuterRing = outerRing;
        store.voxelDrawnFarOuterRing = farOuterRing;
        store.voxelDrawnRadius = voxelRadius;
        store.voxelCoverRadius = LodCoverage.continuousCoverRadius(
            outerRing, farOuterRing, chunkRadius);
        if (totalFaces == 0 || (outerRing == 0 && farOuterRing == 0)) {
            store.clearVoxelCover();
            return;
        }
        if (count == store.voxelDrawnMeshCount && sameMeshes(store, count)) {
            return;
        }
        LodVoxelCommit.commitSelection(store, ctx, count, totalFaces, outerRing, farOuterRing,
            camChunkX, camChunkZ);
    }

    private static int[] selectNearRings(LodVoxelStore store, LodVoxelCache cache,
                                         int camChunkX, int camChunkZ,
                                         int cameraChunkX, int cameraChunkZ,
                                         int renderDistance, int chunkRadius, int quality,
                                         int maxFaces, int count, int totalFaces) {
        LodVoxelMesher.Mesh[] selected = store.voxelMeshScratch;
        int outerRing = 0;
        int requestRing = Math.min(chunkRadius,
            Math.max(4, Math.max(store.voxelDrawnOuterRing + 8, store.voxelRequestRing)));
        if (store.voxelRequestRing < chunkRadius && cache.pendingCount() < 512) {
            requestRing = Math.min(chunkRadius, requestRing + 8);
        }
        store.voxelRequestRing = requestRing;
        boolean ringsComplete = true;
        boolean drawVanillaCore = renderDistance <= 4;
        for (int d = 0; d < requestRing; d++) {
            boolean ringComplete = true;
            boolean budgetHit = false;
            for (int dz = -d - 1; dz <= d; dz++) {
                for (int dx = -d - 1; dx <= d; dx++) {
                    if (LodCoverage.nearRing(dx) != d && LodCoverage.nearRing(dz) != d) {
                        continue;
                    }
                    int worldChunkX = camChunkX + dx;
                    int worldChunkZ = camChunkZ + dz;
                    boolean innerChunk = Math.max(Math.abs(worldChunkX - cameraChunkX),
                        Math.abs(worldChunkZ - cameraChunkZ)) <= renderDistance;
                    if (!drawVanillaCore && LodInnerCoverage.insideVanillaCore(worldChunkX,
                        worldChunkZ, cameraChunkX, cameraChunkZ, renderDistance)) {
                        continue;
                    }
                    int shift = LodVoxelStore.voxelShiftForRing(d * 16, quality);
                    LodVoxelMesher.Mesh mesh = cache.get(worldChunkX, worldChunkZ, shift);
                    if (mesh == null || mesh == LodVoxelMesher.Mesh.UNAVAILABLE) {
                        if (!innerChunk) {
                            ringComplete = false;
                        }
                        continue;
                    }
                    if (mesh.faces() == 0) {
                        continue;
                    }
                    if (totalFaces + mesh.faces() > maxFaces) {
                        budgetHit = true;
                        continue;
                    }
                    if (count == selected.length) {
                        int grown = Math.max(64, Math.min(selected.length * 2, 16384));
                        selected = Arrays.copyOf(selected, grown);
                        store.voxelMeshScratch = selected;
                    }
                    selected[count++] = mesh;
                    totalFaces += mesh.faces();
                    store.voxelSelectedGpu.add(store.voxelGpuFor(mesh,
                        worldChunkX * 16.0, worldChunkZ * 16.0,
                        worldChunkX * 16.0 + 16.0, worldChunkZ * 16.0 + 16.0));
                }
            }
            if (ringsComplete) {
                if (ringComplete && !budgetHit) {
                    outerRing = d + 1;
                } else {
                    ringsComplete = false;
                }
            }
        }
        return new int[]{count, totalFaces, outerRing};
    }

    private static int[] selectFarRings(LodVoxelStore store, LodVoxelCache cache,
                                        int camChunkX, int camChunkZ,
                                        int geomRadius, int nearSuperRadius, int quality,
                                        int maxFaces, int count, int totalFaces) {
        LodVoxelMesher.Mesh[] selected = store.voxelMeshScratch;
        int superRadius = Math.max(0, (geomRadius + 63) >> 6);
        int camSuperX = camChunkX >> 2;
        int camSuperZ = camChunkZ >> 2;
        int farOuterRing = 0;
        int requestFar = Math.min(superRadius,
            Math.max(nearSuperRadius + 4,
                Math.max(store.voxelDrawnFarOuterRing + 4, store.voxelFarRequestRing)));
        if (store.voxelFarRequestRing < superRadius && cache.pendingCount() < 512) {
            requestFar = Math.min(superRadius, requestFar + 4);
        }
        store.voxelFarRequestRing = requestFar;
        for (int d = nearSuperRadius; d < requestFar; d++) {
            int ringCells = 0;
            int ringDrawn = 0;
            boolean budgetHit = false;
            int shift = LodRingQuality.superShift(d, quality);
            for (int dz = -d; dz <= d; dz++) {
                for (int dx = -d; dx <= d; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != d) {
                        continue;
                    }
                    if (dx >= -nearSuperRadius && dx < nearSuperRadius
                        && dz >= -nearSuperRadius && dz < nearSuperRadius) {
                        continue;
                    }
                    ringCells++;
                    LodVoxelMesher.Mesh mesh = cache.getRegion(
                        camSuperX + dx, camSuperZ + dz, 4, shift);
                    if (mesh == null || mesh == LodVoxelMesher.Mesh.UNAVAILABLE) {
                        continue;
                    }
                    ringDrawn++;
                    if (mesh.faces() == 0) {
                        continue;
                    }
                    if (totalFaces + mesh.faces() > maxFaces) {
                        budgetHit = true;
                        ringDrawn--;
                        continue;
                    }
                    if (count == selected.length) {
                        int grown = Math.max(64, Math.min(selected.length * 2, 32768));
                        selected = Arrays.copyOf(selected, grown);
                        store.voxelMeshScratch = selected;
                    }
                    selected[count++] = mesh;
                    totalFaces += mesh.faces();
                    int superWorldX = (camSuperX + dx) * 64;
                    int superWorldZ = (camSuperZ + dz) * 64;
                    store.voxelSelectedGpu.add(store.voxelGpuFor(mesh,
                        superWorldX, superWorldZ, superWorldX + 64.0, superWorldZ + 64.0));
                }
            }
            if (!budgetHit && ringCells > 0 && ringDrawn * 10 >= ringCells * 9) {
                farOuterRing = d + 1;
            }
        }
        return new int[]{count, totalFaces, farOuterRing};
    }

    private static boolean sameMeshes(LodVoxelStore store, int count) {
        LodVoxelMesher.Mesh[] selected = store.voxelMeshScratch;
        for (int k = 0; k < count; k++) {
            if (store.voxelDrawnMeshes[k] != selected[k]) {
                return false;
            }
        }
        return true;
    }

    public static float updateFogRadius(LodVoxelStore store, int geomRadius) {
        float fogTarget = LodFogRange.far(store.voxelCoverRadius, geomRadius);
        if (store.voxelFogHoldUntilNanos != 0L) {
            if (store.voxelCoverRadius >= store.voxelFogRadius * 0.9f
                || System.nanoTime() >= store.voxelFogHoldUntilNanos) {
                store.voxelFogHoldUntilNanos = 0L;
            }
        }
        boolean fogHold = store.voxelFogHoldUntilNanos != 0L;
        if (store.voxelFogRadius <= 0.0f) {
            store.voxelFogRadius = fogTarget;
        } else if (fogTarget < store.voxelFogRadius && fogHold) {
            // Keep current fog distance while rebuilding after anchor/world switch.
        } else if (fogTarget < store.voxelFogRadius) {
            store.voxelFogRadius = Math.max(fogTarget, store.voxelFogRadius - 16.0f);
        } else {
            store.voxelFogRadius = Math.min(fogTarget, store.voxelFogRadius + 8.0f);
        }
        return store.voxelFogRadius;
    }
}
