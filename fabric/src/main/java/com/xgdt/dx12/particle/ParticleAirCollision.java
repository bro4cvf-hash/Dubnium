package com.xgdt.dx12.particle;

import java.lang.ref.WeakReference;
import java.util.List;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.PositionCollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Fast-path collision skip for airborne particles in MC 26.2 (Polydium port).
 *
 * <p>When a particle calls {@code Entity.collideBoundingBox(CollisionContext, Vec3, AABB, Level, List)}
 * using a {@link PositionCollisionContext} and no extra potential hit shapes, this helper checks
 * whether every {@link LevelChunkSection} overlapped by the epsilon-expanded swept AABB is loaded
 * and {@link LevelChunkSection#hasOnlyAir()}. If so, vanilla block-collision iteration can be skipped
 * and the requested movement returned directly.
 *
 * <p>Any non-particle context, non-empty shape list, out-of-bounds Y range, unloaded chunk, or
 * non-air section conservatively falls through to vanilla collision resolution.
 */
public final class ParticleAirCollision {

    /** Matches vanilla {@code BlockCollisions} epsilon padding around the swept box. */
    public static final double EPSILON = 1.0e-7;

    private static final ThreadLocal<AirCache> AIR_CACHE = ThreadLocal.withInitial(AirCache::new);

    private ParticleAirCollision() {}

    /**
     * Pure-Java helper computing the inclusive chunk-section coordinate bounds overlapped by an
     * AABB swept by {@code (dx, dy, dz)} with {@link #EPSILON} padding.
     *
     * @param out receives {@code [minSecX, minSecY, minSecZ, maxSecX, maxSecY, maxSecZ]}
     */
    public static void computeSweptSectionBounds(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            double dx, double dy, double dz,
            int[] out) {
        double sMinX = (dx < 0.0 ? minX + dx : minX) - EPSILON;
        double sMaxX = (dx > 0.0 ? maxX + dx : maxX) + EPSILON;
        double sMinY = (dy < 0.0 ? minY + dy : minY) - EPSILON;
        double sMaxY = (dy > 0.0 ? maxY + dy : maxY) + EPSILON;
        double sMinZ = (dz < 0.0 ? minZ + dz : minZ) - EPSILON;
        double sMaxZ = (dz > 0.0 ? maxZ + dz : maxZ) + EPSILON;

        out[0] = floorToBlock(sMinX) >> 4;
        out[1] = floorToBlock(sMinY) >> 4;
        out[2] = floorToBlock(sMinZ) >> 4;
        out[3] = floorToBlock(sMaxX) >> 4;
        out[4] = floorToBlock(sMaxY) >> 4;
        out[5] = floorToBlock(sMaxZ) >> 4;
    }

    private static int floorToBlock(double value) {
        int i = (int) value;
        return value < (double) i ? i - 1 : i;
    }

    private static boolean isFinite(double v) {
        return Double.isFinite(v);
    }

    /**
     * Returns {@code true} if the collision check is a particle {@link PositionCollisionContext}
     * sweep whose entire epsilon-expanded swept AABB lies inside loaded air-only chunk sections.
     *
     * <p>When this method returns {@code false}, callers MUST fall through to vanilla collision.
     */
    public static boolean canSkipCollision(
            CollisionContext context,
            Vec3 movement,
            AABB box,
            Level level,
            List<VoxelShape> potentialHits) {
        if (context == null || context.getClass() != PositionCollisionContext.class) {
            return false;
        }
        if (potentialHits != null && !potentialHits.isEmpty()) {
            return false;
        }
        if (movement == null || box == null || level == null) {
            return false;
        }
        if (!isFinite(movement.x) || !isFinite(movement.y) || !isFinite(movement.z)
                || !isFinite(box.minX) || !isFinite(box.minY) || !isFinite(box.minZ)
                || !isFinite(box.maxX) || !isFinite(box.maxY) || !isFinite(box.maxZ)) {
            return false;
        }

        AirCache cache = AIR_CACHE.get();
        int[] b = cache.bounds;
        computeSweptSectionBounds(
            box.minX, box.minY, box.minZ,
            box.maxX, box.maxY, box.maxZ,
            movement.x, movement.y, movement.z,
            b
        );

        int minSecX = b[0];
        int minSecY = b[1];
        int minSecZ = b[2];
        int maxSecX = b[3];
        int maxSecY = b[4];
        int maxSecZ = b[5];

        if (minSecY < level.getMinSectionY() || maxSecY > level.getMaxSectionY()) {
            return false;
        }

        long gameTime = level.getGameTime();
        boolean sameLevelAndTick = cache.matchesLevelAndTick(level, gameTime);
        if (!sameLevelAndTick) {
            cache.resetFor(level, gameTime);
        }

        // Fast path: single-section sweep matching the memoized empty section (still reads hasOnlyAir live).
        if (sameLevelAndTick
                && minSecX == maxSecX && minSecY == maxSecY && minSecZ == maxSecZ
                && minSecX == cache.lastCx && minSecY == cache.lastSecY && minSecZ == cache.lastCz) {
            LevelChunkSection cachedSection = cache.lastSection;
            if (cachedSection != null && cachedSection.hasOnlyAir()) {
                return true;
            }
            return false;
        }

        for (int cx = minSecX; cx <= maxSecX; cx++) {
            for (int cz = minSecZ; cz <= maxSecZ; cz++) {
                LevelChunk chunk;
                if (cx == cache.lastCx && cz == cache.lastCz && cache.lastChunk != null) {
                    chunk = cache.lastChunk;
                } else {
                    chunk = level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk == null) {
                        return false;
                    }
                    cache.lastCx = cx;
                    cache.lastCz = cz;
                    cache.lastChunk = chunk;
                    cache.lastSection = null;
                    cache.lastSecY = Integer.MIN_VALUE;
                }

                LevelChunkSection[] sections = chunk.getSections();
                for (int secY = minSecY; secY <= maxSecY; secY++) {
                    int secIdx = level.getSectionIndexFromSectionY(secY);
                    if (secIdx < 0 || secIdx >= sections.length) {
                        return false;
                    }
                    LevelChunkSection section = sections[secIdx];
                    if (section == null || !section.hasOnlyAir()) {
                        return false;
                    }
                    cache.lastSecY = secY;
                    cache.lastSection = section;
                }
            }
        }
        return true;
    }

    private static final class AirCache {
        final int[] bounds = new int[6];
        WeakReference<Level> lastLevelRef;
        long lastGameTime = Long.MIN_VALUE;
        int lastCx = Integer.MIN_VALUE;
        int lastSecY = Integer.MIN_VALUE;
        int lastCz = Integer.MIN_VALUE;
        LevelChunk lastChunk;
        LevelChunkSection lastSection;

        boolean matchesLevelAndTick(Level level, long gameTime) {
            return this.lastGameTime == gameTime
                && this.lastLevelRef != null
                && this.lastLevelRef.get() == level;
        }

        void resetFor(Level level, long gameTime) {
            this.lastLevelRef = new WeakReference<>(level);
            this.lastGameTime = gameTime;
            this.lastCx = Integer.MIN_VALUE;
            this.lastSecY = Integer.MIN_VALUE;
            this.lastCz = Integer.MIN_VALUE;
            this.lastChunk = null;
            this.lastSection = null;
        }
    }
}
