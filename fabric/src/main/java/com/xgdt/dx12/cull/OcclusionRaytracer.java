package com.xgdt.dx12.cull;

import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Conservative 3D Amanatides &amp; Woo DDA voxel raytracer with empty-section skipping
 * for {@link OcclusionCuller}.
 */
final class OcclusionRaytracer {
    private static final double RAY_TARGET_MARGIN = 0.35; // avoid self-occlusion against adjacent wall
    private static final int MAX_RAY_STEPS = 192;

    private OcclusionRaytracer() {}

    /**
     * Tests 9 points of the expanded AABB (center + 8 corners).
     * Returns {@code true} (occluded) ONLY if ALL 9 rays hit a solid full-cube opaque block
     * before reaching the target point. Writes the number of rays cast to {@code raysOut[0]}.
     */
    static boolean isBoxOccluded(
        ClientLevel level,
        ClientChunkCache chunkSource,
        double cx, double cy, double cz,
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ,
        int[] raysOut
    ) {
        double midX = (minX + maxX) * 0.5;
        double midY = (minY + maxY) * 0.5;
        double midZ = (minZ + maxZ) * 0.5;
        int raysUsed = 0;

        // Test center first — most visible objects early-out on ray 1!
        raysUsed++;
        if (!isRayOccluded(level, chunkSource, cx, cy, cz, midX, midY, midZ)) {
            raysOut[0] = raysUsed;
            return false;
        }

        // Test all 8 corners
        for (int xi = 0; xi <= 1; xi++) {
            double tx = xi == 0 ? minX : maxX;
            for (int yi = 0; yi <= 1; yi++) {
                double ty = yi == 0 ? minY : maxY;
                for (int zi = 0; zi <= 1; zi++) {
                    double tz = zi == 0 ? minZ : maxZ;
                    raysUsed++;
                    if (!isRayOccluded(level, chunkSource, cx, cy, cz, tx, ty, tz)) {
                        raysOut[0] = raysUsed;
                        return false;
                    }
                }
            }
        }
        raysOut[0] = raysUsed;
        return true;
    }

    /**
     * Returns {@code true} ONLY if an opaque full-cube block ({@link BlockState#isSolidRender()})
     * blocks the segment before reaching the target margin.
     * Unloaded chunks, exceptions, and out-of-bounds Y fail open (return {@code false}).
     */
    static boolean isRayOccluded(
        ClientLevel level,
        ClientChunkCache chunkSource,
        double sx, double sy, double sz,
        double ex, double ey, double ez
    ) {
        double dx = ex - sx;
        double dy = ey - sy;
        double dz = ez - sz;
        double rayLen = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double stopDist = rayLen - RAY_TARGET_MARGIN;
        if (stopDist <= 0.5) {
            return false;
        }

        double invLen = 1.0 / rayLen;
        double dirX = dx * invLen;
        double dirY = dy * invLen;
        double dirZ = dz * invLen;

        int x = Mth.floor(sx);
        int y = Mth.floor(sy);
        int z = Mth.floor(sz);

        int stepX = dirX > 0.0 ? 1 : (dirX < 0.0 ? -1 : 0);
        int stepY = dirY > 0.0 ? 1 : (dirY < 0.0 ? -1 : 0);
        int stepZ = dirZ > 0.0 ? 1 : (dirZ < 0.0 ? -1 : 0);

        double tDeltaX = stepX != 0 ? Math.abs(1.0 / dirX) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(1.0 / dirY) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(1.0 / dirZ) : Double.POSITIVE_INFINITY;

        double tMaxX = stepX > 0 ? (x + 1.0 - sx) * tDeltaX : (stepX < 0 ? (sx - x) * tDeltaX : Double.POSITIVE_INFINITY);
        double tMaxY = stepY > 0 ? (y + 1.0 - sy) * tDeltaY : (stepY < 0 ? (sy - y) * tDeltaY : Double.POSITIVE_INFINITY);
        double tMaxZ = stepZ > 0 ? (z + 1.0 - sz) * tDeltaZ : (stepZ < 0 ? (sz - z) * tDeltaZ : Double.POSITIVE_INFINITY);

        int lastChunkX = Integer.MIN_VALUE;
        int lastChunkZ = Integer.MIN_VALUE;
        int lastSectionY = Integer.MIN_VALUE;
        LevelChunk cachedChunk = null;
        LevelChunkSection cachedSection = null;
        boolean cachedSectionEmpty = true;

        for (int step = 0; step < MAX_RAY_STEPS; step++) {
            double t;
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    t = tMaxX; x += stepX; tMaxX += tDeltaX;
                } else {
                    t = tMaxZ; z += stepZ; tMaxZ += tDeltaZ;
                }
            } else {
                if (tMaxY < tMaxZ) {
                    t = tMaxY; y += stepY; tMaxY += tDeltaY;
                } else {
                    t = tMaxZ; z += stepZ; tMaxZ += tDeltaZ;
                }
            }

            if (t >= stopDist || level.isOutsideBuildHeight(y)) {
                return false;
            }

            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            if (chunkX != lastChunkX || chunkZ != lastChunkZ) {
                lastChunkX = chunkX;
                lastChunkZ = chunkZ;
                lastSectionY = Integer.MIN_VALUE;
                try {
                    cachedChunk = chunkSource.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                } catch (Throwable ignored) {
                    return false;
                }
                if (cachedChunk == null) {
                    return false;
                }
            }

            int sectionY = y >> 4;
            if (sectionY != lastSectionY) {
                lastSectionY = sectionY;
                try {
                    int secIdx = cachedChunk.getSectionIndex(y);
                    LevelChunkSection[] sections = cachedChunk.getSections();
                    if (secIdx >= 0 && secIdx < sections.length) {
                        cachedSection = sections[secIdx];
                        cachedSectionEmpty = (cachedSection == null || cachedSection.hasOnlyAir());
                    } else {
                        cachedSection = null;
                        cachedSectionEmpty = true;
                    }
                } catch (Throwable ignored) {
                    return false;
                }
            }
            if (cachedSectionEmpty) {
                continue;
            }

            try {
                BlockState state = cachedSection.getBlockState(x & 15, y & 15, z & 15);
                if (state != null && state.isSolidRender()) {
                    return true;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }
}
