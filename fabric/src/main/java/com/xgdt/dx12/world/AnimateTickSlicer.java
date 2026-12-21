package com.xgdt.dx12.world;

import com.xgdt.dx12.entity.ClientTickSlicer;

/**
 * Pure-Java intra-tick time-slicer for {@code ClientLevel.animateTick(int, int, int)}.
 *
 * <p>Vanilla executes a fixed {@value #PAIRS_PER_TICK} pairs (radius 16 + radius 32 = 1,334
 * block + fluid lookups) synchronously inside a single 20 Hz tick. This slicer spreads those
 * pairs across multiple render frames while flushing leftovers if the next tick arrives early.
 *
 * <p>Toggle via {@code -Ddx12.animateTickSlicer=false} and tune slice count via
 * {@code -Ddx12.animateTickSlices=N} (default {@code 8}, clamped to {@code 1..32}).
 */
public final class AnimateTickSlicer {

    public static final boolean ENABLED =
        ClientTickSlicer.resolveEnabled(System.getProperty("dx12.animateTickSlicer"));
    public static final int DEFAULT_SLICES =
        ClientTickSlicer.resolveSlices(System.getProperty("dx12.animateTickSlices"), 8);
    public static final long MAX_SLICE_WALL_NS =
        resolveMaxWallNs(System.getProperty("dx12.animateTickMaxWallUs"), 500L);
    public static final int PAIRS_PER_TICK = 667;

    private static long resolveMaxWallNs(String prop, long defaultUs) {
        long us = defaultUs;
        if (prop != null && !prop.isBlank()) {
            try {
                us = Long.parseLong(prop.trim());
            } catch (NumberFormatException ignored) {
                us = defaultUs;
            }
        }
        if (us < 50L) {
            us = 50L;
        } else if (us > 10_000L) {
            us = 10_000L;
        }
        return us * 1_000L;
    }

    private static final AnimateTickSlicer SHARED = new AnimateTickSlicer(DEFAULT_SLICES);

    @FunctionalInterface
    public interface PairTicker {
        void tickPair(int x, int y, int z, Object markerTarget);
    }

    /** Duck interface implemented by {@code ClientLevelAnimateTickSlicerMixin}. */
    public interface SlicedLevel {
        int dx12_drainAnimateTickSlice();

        int dx12_drainAnimateTickSlice(long deadlineNs);
    }

    private final int slices;
    private Object activeLevel;
    private int originX;
    private int originY;
    private int originZ;
    private Object markerTarget;
    private int remaining;
    private int budget;

    public AnimateTickSlicer(int slices) {
        this.slices = slices < 1 ? 1 : Math.min(slices, 32);
    }

    public static void beginSharedTick(
            Object level, int x, int y, int z, Object markerTarget, PairTicker flushTicker) {
        SHARED.beginTick(level, x, y, z, markerTarget, flushTicker);
    }

    public static int drainSharedSlice(Object level, PairTicker ticker) {
        return SHARED.drainSlice(level, ticker, 0L);
    }

    public static int drainSharedSlice(Object level, PairTicker ticker, long deadlineNs) {
        return SHARED.drainSlice(level, ticker, deadlineNs);
    }

    public static void clearShared() {
        SHARED.clear();
    }

    public void beginTick(
            Object level, int x, int y, int z, Object markerTarget, PairTicker flushTicker) {
        if (this.activeLevel != level) {
            clear();
        } else if (this.remaining > 0 && flushTicker != null) {
            flushRemaining(level, flushTicker);
        }
        this.activeLevel = level;
        this.originX = x;
        this.originY = y;
        this.originZ = z;
        this.markerTarget = markerTarget;
        this.remaining = PAIRS_PER_TICK;
        this.budget = this.slices == 1
            ? PAIRS_PER_TICK
            : (PAIRS_PER_TICK + this.slices - 1) / this.slices;
        if (this.slices == 1 && flushTicker != null) {
            flushRemaining(level, flushTicker);
        }
    }

    public int drainSlice(Object level, PairTicker ticker) {
        return drainSlice(level, ticker, 0L);
    }

    public int drainSlice(Object level, PairTicker ticker, long deadlineNs) {
        if (this.remaining <= 0) {
            return 0;
        }
        if (this.activeLevel != level || ticker == null) {
            clear();
            return 0;
        }
        return drainCount(Math.min(this.remaining, this.budget), ticker, deadlineNs);
    }

    public int flushRemaining(Object level, PairTicker ticker) {
        if (this.remaining <= 0) {
            return 0;
        }
        if (this.activeLevel != level || ticker == null) {
            clear();
            return 0;
        }
        return drainCount(this.remaining, ticker, 0L);
    }

    private int drainCount(int count, PairTicker ticker, long deadlineNs) {
        int x = this.originX;
        int y = this.originY;
        int z = this.originZ;
        Object target = this.markerTarget;
        long effectiveDeadline = deadlineNs;
        if (effectiveDeadline > 0L) {
            long capDeadline = System.nanoTime() + MAX_SLICE_WALL_NS;
            if (capDeadline < effectiveDeadline) {
                effectiveDeadline = capDeadline;
            }
        }
        int drained = 0;
        while (drained < count && this.remaining > 0) {
            if (effectiveDeadline > 0L && drained > 0 && System.nanoTime() >= effectiveDeadline) {
                break;
            }
            this.remaining--;
            drained++;
            ticker.tickPair(x, y, z, target);
            if (effectiveDeadline > 0L && System.nanoTime() >= effectiveDeadline) {
                break;
            }
        }
        if (this.remaining <= 0) {
            this.remaining = 0;
            this.budget = 0;
            this.markerTarget = null;
        }
        return drained;
    }

    public void clear() {
        this.remaining = 0;
        this.budget = 0;
        this.activeLevel = null;
        this.markerTarget = null;
    }

    public int remaining() {
        return this.remaining;
    }

    public int budget() {
        return this.budget;
    }

    public boolean hasRemaining() {
        return this.remaining > 0;
    }

    public Object activeLevel() {
        return this.activeLevel;
    }
}
