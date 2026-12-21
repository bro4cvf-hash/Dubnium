package com.xgdt.dx12.world;

import com.xgdt.dx12.dx12.ReloadInvalidationHook;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lock-free separable sliding-window biome tint cache (Better Biome Blend algorithm + upgrades).
 *
 * <p>Key improvements over vanilla MC 26.2 {@code BlockTintCache} and standard Better Biome Blend:
 * <ul>
 *   <li><b>O(1) per block regardless of radius</b> (up to radius 14 = 29&times;29 blend) using
 *       two-pass 1D separable sliding-window box blur with double accumulators (zero drift).</li>
 *   <li><b>Single-color fast path</b>: if all samples in the {@code (16 + 2R)^2} neighborhood share
 *       the same color, skips both OKLab conversion and blur passes completely.</li>
 *   <li><b>Cached OKLab perceptual blending</b>: uses {@link BiomeBlendOklab}'s 32-slot direct-mapped
 *       RGB&rarr;OKLab cache + sRGB LUTs (zero {@code cbrt} calls on repeated biome colors).</li>
 *   <li><b>Lock-free read path</b>: per-thread hot-layer memo + {@link ConcurrentHashMap} backed
 *       by chunk-keyed invalidation (no {@code ReentrantReadWriteLock} contention across workers).</li>
 *   <li><b>Zero per-layer scratch allocations</b>: thread-local primitive buffers up to
 *       {@code R = 14} ({@code 44 &times; 44}).</li>
 *   <li><b>Correct wide-radius invalidation</b>: invalidates {@code ceil(R / 16)} neighbor chunks
 *       on chunk load to avoid biome seams.</li>
 * </ul>
 */
public final class BiomeBlendCache {

    public static final int MAX_RADIUS = 14;
    private static final int MAX_CHUNKS_PER_RESOLVER = 1024;

    private static final ConcurrentHashMap<Object, ResolverTable> TABLES = new ConcurrentHashMap<>();
    private static final AtomicInteger VERSION = new AtomicInteger(1);
    private static final ThreadLocal<HotSlot> HOT = ThreadLocal.withInitial(HotSlot::new);

    private static volatile Object activeLevel;
    private static volatile int activeRadius = -1;
    private static volatile boolean activeOklab = true;

    static {
        ReloadInvalidationHook.onResourceReload(BiomeBlendCache::invalidateAll);
    }

    private BiomeBlendCache() {}

    @FunctionalInterface
    public interface SampleFn {
        int sample(int worldX, int worldY, int worldZ);
    }

    public static int clampRadius(int radius) {
        if (radius < 0) {
            return 0;
        }
        return Math.min(radius, MAX_RADIUS);
    }

    public static void ensureContext(Object level, int radius, boolean oklab) {
        int clamped = clampRadius(radius);
        if (activeLevel != level || activeRadius != clamped || activeOklab != oklab) {
            activeLevel = level;
            activeRadius = clamped;
            activeOklab = oklab;
            invalidateAll();
        }
    }

    public static void invalidateAll() {
        VERSION.incrementAndGet();
        TABLES.clear();
    }

    public static void invalidateForChunk(int chunkX, int chunkZ) {
        int r = activeRadius;
        int chunkRadius = r <= 0 ? 0 : (r + 15) >> 4;
        for (ResolverTable table : TABLES.values()) {
            for (int dx = -chunkRadius; dx <= chunkRadius; dx++) {
                for (int dz = -chunkRadius; dz <= chunkRadius; dz++) {
                    long key = packChunk(chunkX + dx, chunkZ + dz);
                    ChunkEntry removed = table.chunks.remove(key);
                    if (removed != null) {
                        removed.invalidated = true;
                    }
                }
            }
        }
    }

    public static int getColor(
        Object level,
        Object resolver,
        int worldX,
        int worldY,
        int worldZ,
        int radius,
        boolean oklab,
        SampleFn sampler
    ) {
        int r = clampRadius(radius);
        ensureContext(level, r, oklab);
        int ver = VERSION.get();
        int chunkX = worldX >> 4;
        int chunkZ = worldZ >> 4;
        int localIdx = ((worldZ & 15) << 4) | (worldX & 15);

        HotSlot hot = HOT.get();
        ChunkEntry hotChunk = hot.chunk;
        if (hot.version == ver
                && hot.resolver == resolver
                && hot.chunkX == chunkX
                && hot.chunkZ == chunkZ
                && hot.y == worldY
                && hotChunk != null
                && !hotChunk.invalidated
                && hot.layer != null) {
            return hot.layer[localIdx];
        }

        ResolverTable table = TABLES.get(resolver);
        if (table == null) {
            ResolverTable created = new ResolverTable();
            ResolverTable prev = TABLES.putIfAbsent(resolver, created);
            table = prev != null ? prev : created;
        }

        long chunkKey = packChunk(chunkX, chunkZ);
        ChunkEntry entry = table.chunks.get(chunkKey);
        if (entry == null || entry.invalidated) {
            if (table.chunks.size() >= MAX_CHUNKS_PER_RESOLVER) {
                VERSION.incrementAndGet();
                table.chunks.clear();
                ver = VERSION.get();
            }
            entry = new ChunkEntry();
            ChunkEntry prev = table.chunks.putIfAbsent(chunkKey, entry);
            if (prev != null && !prev.invalidated) {
                entry = prev;
            }
        }

        int[] layer = entry.layers.get(worldY);
        if (layer == null) {
            layer = new int[256];
            computeLayer(chunkX << 4, worldY, chunkZ << 4, r, oklab, sampler, layer);
            int[] prev = entry.layers.putIfAbsent(worldY, layer);
            if (prev != null) {
                layer = prev;
            }
        }

        hot.version = ver;
        hot.resolver = resolver;
        hot.chunkX = chunkX;
        hot.chunkZ = chunkZ;
        hot.y = worldY;
        hot.chunk = entry;
        hot.layer = layer;

        return layer[localIdx];
    }

    /**
     * Pure separable sliding-window 2D box blur (unit-testable without Minecraft bootstrap).
     *
     * @param baseX world X of local block (0, 0)
     * @param y world Y coordinate
     * @param baseZ world Z of local block (0, 0)
     * @param radius clamped blend radius in {@code [0, MAX_RADIUS]}
     * @param oklab whether to average in perceptual OKLab space instead of raw RGB
     * @param sampler biome color callback
     * @param outLayer output {@code int[256]} indexed as {@code (lz << 4) | lx}
     */
    public static void computeLayer(
        int baseX,
        int y,
        int baseZ,
        int radius,
        boolean oklab,
        SampleFn sampler,
        int[] outLayer
    ) {
        BiomeBlendBlur.computeLayer(baseX, y, baseZ, radius, oklab, sampler, outLayer);
    }

    private static long packChunk(int chunkX, int chunkZ) {
        return ((long) chunkX & 0xFFFFFFFFL) | ((long) chunkZ << 32);
    }

    private static final class ResolverTable {
        final ConcurrentHashMap<Long, ChunkEntry> chunks = new ConcurrentHashMap<>();
    }

    private static final class ChunkEntry {
        final ConcurrentHashMap<Integer, int[]> layers = new ConcurrentHashMap<>();
        volatile boolean invalidated;
    }

    private static final class HotSlot {
        int version;
        Object resolver;
        int chunkX;
        int chunkZ;
        int y;
        ChunkEntry chunk;
        int[] layer;
    }
}
