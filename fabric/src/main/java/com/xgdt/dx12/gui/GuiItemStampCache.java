package com.xgdt.dx12.gui;

import com.xgdt.dx12.dx12.ReloadInvalidationHook;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Dirty-stamp cache for animated {@code GuiItemAtlas} slots.
 *
 * <p>MC 26.2 passes {@code discardAfterFrame = state.isAnimated()} to {@code DynamicAtlasAllocator},
 * which causes animated items (including glint/foil-only enchanted items and animated sprites) to
 * be evicted every frame and re-rendered offscreen at full frame rate. This tracker quantizes glint
 * updates into {@link #GLINT_STEP_MS} steps (~16.7 Hz) and animated sprite updates to
 * {@link #getTextureTick()} (20 Hz) using compact bit-packed stamps so stampable animated items
 * keep their atlas slot alive across frames and only redraw when their stamp changes.</p>
 */
public final class GuiItemStampCache {

    /** Bit flag: item contains at least one animated sprite quad. */
    public static final int FLAG_SPRITE = 1;

    /** Bit flag: standard 2D foil is stripped from the atlas slot and drawn as a separate overlay. */
    public static final int FLAG_GLINT = 2;

    /** Bit flag: foil is baked into the atlas slot and requires quantized redraws. */
    public static final int FLAG_FOIL = 4;

    /** Glint animation step interval in milliseconds (~16.7 Hz). */
    public static final long GLINT_STEP_MS = 60L;

    /** Backwards-compatible alias for {@link #GLINT_STEP_MS}. */
    public static final long GLINT_BUCKET_MS = GLINT_STEP_MS;

    /** Maximum number of tracked identity entries before LRU eviction. */
    public static final int MAX_ENTRIES = 2048;

    private static final int REASON_MASK = 7;

    private static final AtomicLong TEXTURE_TICK = new AtomicLong();
    private static final AtomicInteger GLINT_EPOCH = new AtomicInteger();
    private static final AtomicInteger RELOAD_GENERATION = new AtomicInteger();
    private static final Object GLINT_STRENGTH_LOCK = new Object();
    private static volatile long lastGlintStrengthBits = Double.doubleToRawLongBits(Double.NaN);

    static {
        // Use a static generation counter so individual atlas caches never leak in the listener list.
        ReloadInvalidationHook.onResourceReload(GuiItemStampCache::notifyResourceReload);
    }

    private final int maxEntries;
    private final LinkedHashMap<Object, Long> stamps;
    private int observedReloadGeneration;

    public GuiItemStampCache() {
        this(MAX_ENTRIES);
    }

    public GuiItemStampCache(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive: " + maxEntries);
        }
        this.maxEntries = maxEntries;
        this.observedReloadGeneration = RELOAD_GENERATION.get();
        this.stamps = new LinkedHashMap<>(Math.min(maxEntries, 256), 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Object, Long> eldest) {
                return size() > GuiItemStampCache.this.maxEntries;
            }
        };
    }

    /**
     * Increments the shared texture animation tick counter (intended to be called on {@code TextureManager#tick}).
     */
    public static long incrementTextureTick() {
        return TEXTURE_TICK.incrementAndGet();
    }

    public static long getTextureTick() {
        return TEXTURE_TICK.get();
    }

    public static int getGlintEpoch() {
        return GLINT_EPOCH.get();
    }

    /**
     * Updates the observed glint strength option and increments {@link #getGlintEpoch()} when it changes.
     */
    public static int updateGlintStrength(double glintStrength) {
        long bits = Double.doubleToRawLongBits(glintStrength);
        long prev = lastGlintStrengthBits;
        if (bits == prev) {
            return GLINT_EPOCH.get();
        }
        synchronized (GLINT_STRENGTH_LOCK) {
            long current = lastGlintStrengthBits;
            if (bits != current) {
                boolean wasInitialized = !Double.isNaN(Double.longBitsToDouble(current));
                lastGlintStrengthBits = bits;
                if (wasInitialized) {
                    return GLINT_EPOCH.incrementAndGet();
                }
            }
            return GLINT_EPOCH.get();
        }
    }

    /**
     * Bumps the reload generation so all live {@link GuiItemStampCache} instances clear lazily on next use.
     */
    public static void notifyResourceReload() {
        RELOAD_GENERATION.incrementAndGet();
    }

    /**
     * Computes the quantized glint animation frame bucket matching Polydium's cadence.
     */
    public static long computeGlintFrame(long millis, double glintSpeed, int glintEpoch) {
        return (long) (millis * glintSpeed * 8.0) / GLINT_STEP_MS + glintEpoch;
    }

    /**
     * Packs sprite tick and glint frame into a single 64-bit stamp keyed by {@code reasons}.
     *
     * <p>When only {@link #FLAG_GLINT} is set (foil stripped to overlay), neither {@code spriteTick}
     * nor {@code glintFrame} contributes to the stamp, so the atlas slot remains stable across
     * glint animation frames.</p>
     */
    public static long computePackedStamp(long spriteTick, long glintFrame, int reasons) {
        long time = (reasons & FLAG_SPRITE) != 0 ? spriteTick : 0L;
        long frame = (reasons & FLAG_FOIL) != 0 ? glintFrame : 0L;
        return ((time + frame) << 3) | (reasons & REASON_MASK);
    }

    /**
     * Backwards-compatible stamp helper packing glint time bucket and sprite animation hash.
     */
    public static long computeStamp(long nowMs, int spriteAnimHash, boolean hasFoil) {
        long glintBucket = hasFoil ? (nowMs / GLINT_BUCKET_MS) : 0L;
        return (glintBucket << 32) | (spriteAnimHash & 0xFFFFFFFFL);
    }

    /**
     * Returns {@code true} if the item must be redrawn (cache miss, null key, reload invalidation,
     * or changed stamp), updating the stored stamp. Returns {@code false} if unchanged.
     */
    public boolean shouldRedraw(Object identityKey, long newStamp) {
        if (identityKey == null) {
            return true;
        }
        syncReloadGeneration();
        Long previous = this.stamps.get(identityKey);
        if (previous != null && previous.longValue() == newStamp) {
            return false;
        }
        this.stamps.put(identityKey, newStamp);
        return true;
    }

    /**
     * Convenience overload that always returns {@code true} for unstamped dynamic items
     * (e.g., compass/clock/special renderers) so they never freeze.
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
        this.observedReloadGeneration = RELOAD_GENERATION.get();
    }

    public int size() {
        syncReloadGeneration();
        return this.stamps.size();
    }

    public int maxEntries() {
        return this.maxEntries;
    }

    private void syncReloadGeneration() {
        int current = RELOAD_GENERATION.get();
        if (current != this.observedReloadGeneration) {
            this.stamps.clear();
            this.observedReloadGeneration = current;
        }
    }

    static void resetGlobalStateForTest() {
        TEXTURE_TICK.set(0L);
        GLINT_EPOCH.set(0);
        synchronized (GLINT_STRENGTH_LOCK) {
            lastGlintStrengthBits = Double.doubleToRawLongBits(Double.NaN);
        }
    }
}
