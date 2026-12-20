package com.xgdt.dx12.entity;

import com.xgdt.dx12.dx12.PerfClock;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.lang.ref.WeakReference;

/**
 * Single-tick cache of entity blob-shadow block lookups keyed by {@code BlockPos.asLong()}.
 *
 * <p>Avoids repeated {@code chunk.getBlockState}, {@code level.getMaxLocalRawBrightness},
 * {@code isCollisionShapeFullBlock}, and {@code getShape} work when multiple entities (or
 * multiple frames within the same game tick) sample the same block below.
 *
 * <p>Automatically cleared whenever {@link PerfClock#tick} advances or the active level
 * reference changes. Kept free of Minecraft runtime types so the cache logic is directly
 * unit-testable.
 */
public final class EntityShadowBlockCache {
    public record Entry(Object shape, int brightness) {}

    /**
     * Sentinel cached for blocks that cannot receive an entity shadow
     * (invisible render shape, brightness &lt;= 3, non-full collision block, or empty shape).
     */
    public static final Entry NONE = new Entry(null, 0);

    /** Shared client-thread cache instance used by {@code EntityShadowBlockCacheMixin}. */
    public static final EntityShadowBlockCache INSTANCE = new EntityShadowBlockCache();

    private static final int INITIAL_CAPACITY = 256;
    private static final int MAX_ENTRIES = 4096;
    private static final WeakReference<Object> EMPTY_REF = new WeakReference<>(null);

    private final Long2ObjectOpenHashMap<Entry> map;
    private long lastTick = Long.MIN_VALUE;
    private WeakReference<Object> lastLevel = EMPTY_REF;

    public EntityShadowBlockCache() {
        this(INITIAL_CAPACITY);
    }

    public EntityShadowBlockCache(int initialCapacity) {
        this.map = new Long2ObjectOpenHashMap<>(initialCapacity);
    }

    /**
     * Ensures the cache belongs to the current {@link PerfClock#tick} and {@code level},
     * clearing all entries if either changed.
     */
    public void prepare(Object level) {
        prepare(level, PerfClock.tick);
    }

    /**
     * Ensures the cache belongs to {@code tick} and {@code level}, clearing all entries
     * if either changed.
     */
    public void prepare(Object level, long tick) {
        if (tick != this.lastTick || this.lastLevel.get() != level) {
            this.map.clear();
            this.lastTick = tick;
            this.lastLevel = (level != null) ? new WeakReference<>(level) : EMPTY_REF;
        }
    }

    /**
     * Looks up a cached entry for {@code posKey} at the current {@link PerfClock#tick}.
     *
     * @return {@code null} on cache miss, {@link #NONE} for known non-shadow blocks,
     *     or a populated {@link Entry} on a positive hit.
     */
    public Entry get(Object level, long posKey) {
        prepare(level, PerfClock.tick);
        return this.map.get(posKey);
    }

    /**
     * Stores an entry for {@code posKey} at the current {@link PerfClock#tick}.
     * If {@code entry} is {@code null}, {@link #NONE} is stored instead.
     */
    public Entry put(Object level, long posKey, Entry entry) {
        prepare(level, PerfClock.tick);
        Entry stored = (entry != null) ? entry : NONE;
        if (this.map.size() >= MAX_ENTRIES && !this.map.containsKey(posKey)) {
            this.map.clear();
        }
        this.map.put(posKey, stored);
        return stored;
    }

    /** Convenience helper for storing the {@link #NONE} sentinel. */
    public void putNone(Object level, long posKey) {
        put(level, posKey, NONE);
    }

    public int size() {
        return this.map.size();
    }

    public void clear() {
        this.map.clear();
        this.lastTick = Long.MIN_VALUE;
        this.lastLevel = EMPTY_REF;
    }
}
