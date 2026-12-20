package com.xgdt.dx12.gui;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Dirty-stamp cache for animated {@code GuiItemAtlas} slots.
 *
 * <p>MC 26.2 passes {@code discardAfterFrame = state.isAnimated()} to {@code DynamicAtlasAllocator},
 * which causes animated items (including glint/foil-only enchanted items) to be evicted every frame
 * and re-rendered offscreen at full frame rate. This tracker quantizes glint updates into
 * {@link #GLINT_BUCKET_MS} buckets (~16.7 Hz) so stampable animated items keep their atlas slot
 * alive across frames and only redraw when their stamp changes.</p>
 */
public final class GuiItemStampCache {

    /** Glint animation bucket interval in milliseconds (~16.7 Hz). */
    public static final long GLINT_BUCKET_MS = 60L;

    /** Maximum number of tracked identity entries before LRU eviction. */
    public static final int MAX_ENTRIES = 2048;

    private final int maxEntries;
    private final LinkedHashMap<Object, Long> stamps;

    public GuiItemStampCache() {
        this(MAX_ENTRIES);
    }

    public GuiItemStampCache(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive: " + maxEntries);
        }
        this.maxEntries = maxEntries;
        this.stamps = new LinkedHashMap<>(Math.min(maxEntries, 256), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Object, Long> eldest) {
                return size() > GuiItemStampCache.this.maxEntries;
            }
        };
    }

    /**
     * Packs the current glint time bucket and sprite animation hash into a 64-bit stamp.
     */
    public static long computeStamp(long nowMs, int spriteAnimHash, boolean hasFoil) {
        long glintBucket = hasFoil ? (nowMs / GLINT_BUCKET_MS) : 0L;
        return (glintBucket << 32) | (spriteAnimHash & 0xFFFFFFFFL);
    }

    /**
     * Returns {@code true} if the item must be redrawn (cache miss, null key, or changed stamp),
     * updating the stored stamp. Returns {@code false} if the stored stamp matches {@code newStamp}.
     */
    public boolean shouldRedraw(Object identityKey, long newStamp) {
        if (identityKey == null) {
            return true;
        }
        Long previous = this.stamps.get(identityKey);
        if (previous != null && previous.longValue() == newStamp) {
            return false;
        }
        this.stamps.put(identityKey, newStamp);
        return true;
    }

    /**
     * Convenience overload that always returns {@code true} for unstamped dynamic items
     * (e.g., compass/clock/animated sprites/special renderers) so they never freeze.
     */
    public boolean shouldRedraw(Object identityKey, long newStamp, boolean canStamp) {
        if (!canStamp) {
            return true;
        }
        return shouldRedraw(identityKey, newStamp);
    }

    /**
     * Clears all stored stamps (called on atlas close/reset/scale change/resource reload).
     */
    public void clear() {
        this.stamps.clear();
    }

    public int size() {
        return this.stamps.size();
    }

    public int maxEntries() {
        return this.maxEntries;
    }
}
