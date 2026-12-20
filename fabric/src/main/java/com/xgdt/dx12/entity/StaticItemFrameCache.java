package com.xgdt.dx12.entity;

import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import java.util.function.BiPredicate;

/**
 * Pure-Java cache core for stationary, non-map, non-animated item frames.
 *
 * <p>Keyed by entity ID with bounded FIFO/LRU eviction ({@link #MAX_ENTRIES}) and
 * epoch-based invalidation on level change or resource reload. Intentionally free
 * of Minecraft class references so unit tests run without bootstrapping the game.
 */
public final class StaticItemFrameCache {

    public static final int MAX_ENTRIES = 8192;

    private static final Int2ObjectLinkedOpenHashMap<CachedFrameState> ENTRIES =
            new Int2ObjectLinkedOpenHashMap<>(256);

    private static Object currentLevel;
    private static int epoch;

    private static long hits;
    private static long misses;

    private StaticItemFrameCache() {
    }

    /**
     * Retained state for one cached item frame. The {@code frameModelSnapshot} and
     * {@code itemSnapshot} fields hold opaque renderer-side snapshots so this class
     * stays decoupled from Minecraft classes during pure unit tests.
     */
    public static final class CachedFrameState {
        public final int entityId;
        public final int epoch;
        public final Object level;
        public final double x;
        public final double y;
        public final double z;
        public final Object direction;
        public final int rotation;
        public final boolean isGlowFrame;
        public final boolean isInvisible;
        public final int lightCoords;
        public final int outlineColor;
        public final Object itemSnapshot;
        public final int itemCount;
        public final Object frameModelPayload;
        public final Object itemRenderPayload;

        public CachedFrameState(
                int entityId,
                int epoch,
                Object level,
                double x,
                double y,
                double z,
                Object direction,
                int rotation,
                boolean isGlowFrame,
                boolean isInvisible,
                int lightCoords,
                int outlineColor,
                Object itemSnapshot,
                int itemCount,
                Object frameModelPayload,
                Object itemRenderPayload) {
            this.entityId = entityId;
            this.epoch = epoch;
            this.level = level;
            this.x = x;
            this.y = y;
            this.z = z;
            this.direction = direction;
            this.rotation = rotation;
            this.isGlowFrame = isGlowFrame;
            this.isInvisible = isInvisible;
            this.lightCoords = lightCoords;
            this.outlineColor = outlineColor;
            this.itemSnapshot = itemSnapshot;
            this.itemCount = itemCount;
            this.frameModelPayload = frameModelPayload;
            this.itemRenderPayload = itemRenderPayload;
        }

        public boolean matches(
                int expectedEpoch,
                Object level,
                double x,
                double y,
                double z,
                Object direction,
                int rotation,
                boolean isGlowFrame,
                boolean isInvisible,
                int lightCoords,
                int outlineColor,
                Object currentItem,
                int currentItemCount,
                BiPredicate<Object, Object> itemEquals) {
            return this.epoch == expectedEpoch
                    && this.level == level
                    && this.x == x
                    && this.y == y
                    && this.z == z
                    && this.direction == direction
                    && this.rotation == rotation
                    && this.isGlowFrame == isGlowFrame
                    && this.isInvisible == isInvisible
                    && this.lightCoords == lightCoords
                    && this.outlineColor == outlineColor
                    && this.itemCount == currentItemCount
                    && (this.itemSnapshot == currentItem
                            || (itemEquals != null && itemEquals.test(this.itemSnapshot, currentItem)));
        }
    }

    /**
     * Checks if the active level changed and clears the cache if so.
     */
    public static void ensureLevel(Object level) {
        if (level != currentLevel) {
            currentLevel = level;
            clear();
        }
    }

    /**
     * Invalidates all cached entries and advances the epoch.
     */
    public static void clear() {
        ENTRIES.clear();
        epoch++;
    }

    public static int epoch() {
        return epoch;
    }

    public static int size() {
        return ENTRIES.size();
    }

    public static long hits() {
        return hits;
    }

    public static long misses() {
        return misses;
    }

    public static void resetStats() {
        hits = 0L;
        misses = 0L;
    }

    /**
     * Looks up a cached entry for {@code entityId} and validates every visual invariant.
     * Returns the matching entry on cache hit, or {@code null} on miss/invalidation.
     */
    public static CachedFrameState getIfValid(
            int entityId,
            Object level,
            double x,
            double y,
            double z,
            Object direction,
            int rotation,
            boolean isGlowFrame,
            boolean isInvisible,
            int lightCoords,
            int outlineColor,
            Object currentItem,
            int currentItemCount,
            BiPredicate<Object, Object> itemEquals) {
        ensureLevel(level);
        CachedFrameState entry = ENTRIES.get(entityId);
        if (entry != null && entry.matches(
                epoch,
                level,
                x,
                y,
                z,
                direction,
                rotation,
                isGlowFrame,
                isInvisible,
                lightCoords,
                outlineColor,
                currentItem,
                currentItemCount,
                itemEquals)) {
            ENTRIES.getAndMoveToLast(entityId);
            hits++;
            return entry;
        }
        misses++;
        return null;
    }

    /**
     * Stores a validated entry for {@code entityId}, evicting the oldest entry if the
     * cache has reached {@link #MAX_ENTRIES}.
     */
    public static void put(CachedFrameState entry) {
        if (entry == null) {
            return;
        }
        if (entry.level != currentLevel) {
            currentLevel = entry.level;
            clear();
        }
        if (!ENTRIES.containsKey(entry.entityId) && ENTRIES.size() >= MAX_ENTRIES) {
            ENTRIES.removeFirst();
        }
        ENTRIES.putAndMoveToLast(entry.entityId, entry);
    }

    public static CachedFrameState remove(int entityId) {
        return ENTRIES.remove(entityId);
    }
}
