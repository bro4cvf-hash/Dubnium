package com.xgdt.dx12.entity;

import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.ReloadInvalidationHook;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.lang.ref.WeakReference;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.BlockAndLightGetter;

/**
 * Polydium {@code BlockEntityLight} port: caches packed block-entity light coordinates keyed by
 * block position and invalidated via per-section generation stamps.
 *
 * <p>Core {@link #GENERATIONS} and {@link #LIGHT_CACHE} operations are static and pure-Java so
 * they can be unit-tested without bootstrapping Minecraft.
 */
public final class BlockEntityLightCache {
    /** Maximum number of tracked sections before clearing the map and bumping {@link #floor}. */
    public static final int LIMIT = 1 << 19;

    /** Maximum number of cached per-block-entity light entries before clearing. */
    public static final int LIGHT_CACHE_LIMIT = 1 << 19;

    /** Inclusive minimum section Y encodable in 8 signed bits. */
    public static final int MIN_SECTION_Y = -128;

    /** Exclusive maximum section Y encodable in 8 signed bits ({@code y in [-128, 128)}). */
    public static final int MAX_SECTION_Y = 128;

    /** Inclusive minimum section X/Z encodable in 22 signed bits. */
    public static final int MIN_SECTION_XZ = -(1 << 21);

    /** Inclusive maximum section X/Z encodable in 22 signed bits. */
    public static final int MAX_SECTION_XZ = (1 << 21) - 1;

    private static final long SECTION_XZ_MASK = 0x3FFFFFL;
    private static final long SECTION_Y_MASK = 0xFFL;
    private static final long LIGHT_CACHE_MISS = -1L;
    private static final int MAX_COUNTER = Integer.MAX_VALUE - 1;

    private static final Long2IntOpenHashMap GENERATIONS = new Long2IntOpenHashMap();
    private static final Long2LongOpenHashMap LIGHT_CACHE = new Long2LongOpenHashMap();

    private static int counter = 0;
    private static int floor = 0;
    private static WeakReference<Object> activeLevelRef = null;
    private static volatile boolean hookInstalled = false;
    private static volatile Boolean lambDynLightsLoaded = null;

    static {
        GENERATIONS.defaultReturnValue(0);
        LIGHT_CACHE.defaultReturnValue(LIGHT_CACHE_MISS);
    }

    private BlockEntityLightCache() {}

    /**
     * Packs a section coordinate into bits {@code [63..12]}:
     * {@code (sx & 0x3FFFFFL) << 42 | (sy & 0xFFL) << 34 | (sz & 0x3FFFFFL) << 12}.
     * Bits {@code [11..0]} remain zero for optional local block offset packing.
     */
    public static long packSection(int sx, int sy, int sz) {
        return ((sx & SECTION_XZ_MASK) << 42)
            | ((sy & SECTION_Y_MASK) << 34)
            | ((sz & SECTION_XZ_MASK) << 12);
    }

    /** Unpacks signed 22-bit section X coordinate from a packed section or block key. */
    public static int unpackSectionX(long key) {
        return (int) (key >> 42);
    }

    /** Unpacks signed 8-bit section Y coordinate from a packed section or block key. */
    public static int unpackSectionY(long key) {
        return (int) ((key << 22) >> 56);
    }

    /** Unpacks signed 22-bit section Z coordinate from a packed section or block key. */
    public static int unpackSectionZ(long key) {
        return (int) ((key << 30) >> 42);
    }

    /** Packs a block coordinate by combining {@link #packSection} with the 12-bit local offset. */
    public static long packBlock(int x, int y, int z) {
        return packSection(x >> 4, y >> 4, z >> 4)
            | (((long) (x & 0xF)) << 8)
            | (((long) (y & 0xF)) << 4)
            | (z & 0xF);
    }

    /** Returns whether the section coordinate fits inside the packed key layout. */
    public static boolean isInRange(int sx, int sy, int sz) {
        return sy >= MIN_SECTION_Y && sy < MAX_SECTION_Y
            && sx >= MIN_SECTION_XZ && sx <= MAX_SECTION_XZ
            && sz >= MIN_SECTION_XZ && sz <= MAX_SECTION_XZ;
    }

    /** Returns the current generation stamp for section {@code (sx, sy, sz)}. */
    public static int getGeneration(int sx, int sy, int sz) {
        return GENERATIONS.get(packSection(sx, sy, sz));
    }

    /** Returns the current global floor generation. */
    public static int getFloor() {
        return floor;
    }

    /** Returns the current monotonic generation counter. */
    public static int getCounter() {
        return counter;
    }

    /** Returns the number of section entries currently stored in {@link #GENERATIONS}. */
    public static int getSectionMapSize() {
        return GENERATIONS.size();
    }

    /** Returns the number of block-entity light entries currently stored in {@link #LIGHT_CACHE}. */
    public static int getLightCacheSize() {
        return LIGHT_CACHE.size();
    }

    /**
     * Invalidates the 3x3x3 section neighborhood around {@code (sx, sy, sz)}.
     * If adding up to 27 entries would exceed {@link #LIMIT}, clears the maps and bumps
     * {@link #floor}.
     */
    public static void invalidateAround(int sx, int sy, int sz) {
        if (GENERATIONS.size() + 27 > LIMIT || counter >= MAX_COUNTER) {
            rolloverFloor();
            return;
        }
        int next = ++counter;
        for (int dx = -1; dx <= 1; dx++) {
            int nsx = sx + dx;
            if (nsx < MIN_SECTION_XZ || nsx > MAX_SECTION_XZ) {
                continue;
            }
            for (int dy = -1; dy <= 1; dy++) {
                int nsy = sy + dy;
                if (nsy < MIN_SECTION_Y || nsy >= MAX_SECTION_Y) {
                    continue;
                }
                for (int dz = -1; dz <= 1; dz++) {
                    int nsz = sz + dz;
                    if (nsz < MIN_SECTION_XZ || nsz > MAX_SECTION_XZ) {
                        continue;
                    }
                    GENERATIONS.put(packSection(nsx, nsy, nsz), next);
                }
            }
        }
    }

    /** Removes all section generation entries for chunk {@code (cx, cz)} over {@code y in [-128, 128)}. */
    public static void forgetChunk(int cx, int cz) {
        if (cx < MIN_SECTION_XZ || cx > MAX_SECTION_XZ
            || cz < MIN_SECTION_XZ || cz > MAX_SECTION_XZ
            || GENERATIONS.isEmpty()) {
            return;
        }
        for (int sy = MIN_SECTION_Y; sy < MAX_SECTION_Y; sy++) {
            GENERATIONS.remove(packSection(cx, sy, cz));
        }
    }

    /** Clears all cached generations, light values, and active level tracking. */
    public static void reset() {
        GENERATIONS.clear();
        LIGHT_CACHE.clear();
        counter = 0;
        floor = 0;
        GENERATIONS.defaultReturnValue(0);
        activeLevelRef = null;
    }

    /**
     * Looks up a cached packed light value for block {@code (x, y, z)}.
     * Returns {@code -1} on cache miss or stale section generation.
     */
    public static int getCachedLight(int x, int y, int z) {
        int sx = x >> 4;
        int sy = y >> 4;
        int sz = z >> 4;
        if (!isInRange(sx, sy, sz)) {
            return -1;
        }
        long entry = LIGHT_CACHE.get(packBlock(x, y, z));
        if (entry == LIGHT_CACHE_MISS) {
            return -1;
        }
        int entryGen = (int) (entry >>> 32);
        int currentGen = GENERATIONS.get(packSection(sx, sy, sz));
        return entryGen == currentGen ? (int) entry : -1;
    }

    /** Stores a packed light value for block {@code (x, y, z)} tagged with its section generation. */
    public static void putCachedLight(int x, int y, int z, int light) {
        int sx = x >> 4;
        int sy = y >> 4;
        int sz = z >> 4;
        if (!isInRange(sx, sy, sz)) {
            return;
        }
        if (LIGHT_CACHE.size() >= LIGHT_CACHE_LIMIT) {
            LIGHT_CACHE.clear();
        }
        int currentGen = GENERATIONS.get(packSection(sx, sy, sz));
        long packed = (((long) currentGen) << 32) | (light & 0xFFFFFFFFL);
        LIGHT_CACHE.put(packBlock(x, y, z), packed);
    }

    /**
     * Directly inserts a section generation entry. Intended for unit testing overflow behavior
     * without allocating 3x3x3 neighborhoods.
     */
    static void putGenerationForTest(int sx, int sy, int sz, int generation) {
        if (isInRange(sx, sy, sz)) {
            GENERATIONS.put(packSection(sx, sy, sz), generation);
        }
    }

    /** Installs the resource-reload invalidation hook once. */
    public static void installReloadHook() {
        if (hookInstalled) {
            return;
        }
        hookInstalled = true;
        ReloadInvalidationHook.onResourceReload(BlockEntityLightCache::reset);
    }

    /** Returns whether {@code lambdynlights} is loaded, skipping the cache gracefully when present. */
    public static boolean isLambDynLightsLoaded() {
        Boolean cached = lambDynLightsLoaded;
        if (cached != null) {
            return cached;
        }
        boolean loaded = false;
        try {
            loaded = FabricLoader.getInstance().isModLoaded("lambdynlights");
        } catch (Throwable ignored) {
            loaded = false;
        }
        lambDynLightsLoaded = loaded;
        return loaded;
    }

    /**
     * Cached wrapper around {@link LightCoordsUtil#getLightCoords(BlockAndLightGetter, BlockPos)}
     * for block entity render state extraction.
     */
    public static int getLightCoordsCached(BlockAndLightGetter level, BlockPos pos) {
        if (!hookInstalled) {
            installReloadHook();
        }
        if (level == null || pos == null
            || !Dx12Config.getInstance().isBeLightCache()
            || isLambDynLightsLoaded()
            || !RenderSystem.isOnRenderThread()) {
            return LightCoordsUtil.getLightCoords(level, pos);
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || level != mc.level) {
            return LightCoordsUtil.getLightCoords(level, pos);
        }
        Object currentLevel = activeLevelRef != null ? activeLevelRef.get() : null;
        if (currentLevel != level) {
            reset();
            activeLevelRef = new WeakReference<>(level);
        }
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        int cached = getCachedLight(x, y, z);
        if (cached != -1) {
            return cached;
        }
        int computed = LightCoordsUtil.getLightCoords(level, pos);
        putCachedLight(x, y, z, computed);
        return computed;
    }

    public static boolean isFastSectionGenUsable(Object level) {
        if (!hookInstalled) installReloadHook();
        if (level == null || !Dx12Config.getInstance().isBeLightCache()
                || isLambDynLightsLoaded() || !RenderSystem.isOnRenderThread()) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || level != mc.level) return false;
        Object cur = activeLevelRef != null ? activeLevelRef.get() : null;
        if (cur != level) {
            reset();
            activeLevelRef = new WeakReference<>(level);
        }
        return true;
    }

    public static int getGenerationByKey(long sectionKey) {
        return GENERATIONS.get(sectionKey);
    }

    private static void rolloverFloor() {
        GENERATIONS.clear();
        LIGHT_CACHE.clear();
        if (counter >= MAX_COUNTER) {
            counter = 0;
        }
        floor = ++counter;
        GENERATIONS.defaultReturnValue(floor);
    }
}
