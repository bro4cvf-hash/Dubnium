package com.xgdt.dx12.entity;

import java.util.function.Consumer;

/**
 * Pure-Java intra-tick time-slicer for client-side non-player entities.
 *
 * <p>Spreads non-player {@code ClientLevel.tickEntities()} work across multiple render frames
 * within each 50 ms (20 Hz) client tick while preserving exact 1x-per-tick simulation:
 * <ul>
 *   <li>On {@link #beginTick}, any un-drained entities from the previous tick are flushed
 *       immediately (zero dropped ticks even if FPS dips below {@code 20 * slices}).</li>
 *   <li>Between tick frames, {@link #drainSlice} ticks at most
 *       {@code ceil(totalDeferred / slices)} entities per frame.</li>
 *   <li>On world unload / disconnect / world change, {@link #clear} drops all queued references
 *       immediately without retaining stale entity or level objects.</li>
 * </ul>
 *
 * <p>Toggle via {@code -Ddx12.tickSlicer=false} and tune slice count via
 * {@code -Ddx12.tickSlices=N} (default {@code 8}, clamped to {@code 1..32}).
 */
public final class ClientTickSlicer<T> {

    public static final boolean ENABLED = resolveEnabled(System.getProperty("dx12.tickSlicer"), false);
    public static final int DEFAULT_SLICES = resolveSlices(System.getProperty("dx12.tickSlices"), 8);
    public static final long DEFAULT_BUDGET_NS =
        resolveBudgetNs(System.getProperty("dx12.slicerBudgetUs"), 150L);

    private static final ClientTickSlicer<Object> SHARED = new ClientTickSlicer<>(DEFAULT_SLICES);

    private Object[] pending = new Object[64];
    private int pendingCount;
    private int cursor;
    private int sliceBudget;
    private int slices;
    private Object activeLevel;
    private Consumer<Object> activeTicker;

    public ClientTickSlicer(int slices) {
        this.slices = clampSlices(slices);
    }

    public static boolean resolveEnabled(String prop) {
        return resolveEnabled(prop, true);
    }

    public static boolean resolveEnabled(String prop, boolean defaultValue) {
        if (prop == null || prop.isBlank()) {
            return defaultValue;
        }
        String trimmed = prop.trim();
        return !"0".equals(trimmed) && Boolean.parseBoolean(trimmed);
    }

    public static int resolveSlices(String prop, int fallback) {
        if (prop == null || prop.isBlank()) {
            return clampSlices(fallback);
        }
        try {
            return clampSlices(Integer.parseInt(prop.trim()));
        } catch (NumberFormatException ignored) {
            return clampSlices(fallback);
        }
    }

    private static int clampSlices(int slices) {
        if (slices < 1) {
            return 1;
        }
        return Math.min(slices, 32);
    }

    public static long resolveBudgetNs(String prop, long defaultUs) {
        if (prop == null || prop.isBlank()) {
            return defaultUs <= 0L ? 0L : clampBudgetUs(defaultUs) * 1_000L;
        }
        try {
            long us = Long.parseLong(prop.trim());
            if (us <= 0L) {
                return 0L;
            }
            return clampBudgetUs(us) * 1_000L;
        } catch (NumberFormatException ignored) {
            return defaultUs <= 0L ? 0L : clampBudgetUs(defaultUs) * 1_000L;
        }
    }

    private static long clampBudgetUs(long us) {
        if (us < 10L) {
            return 10L;
        }
        return Math.min(us, 50_000L);
    }

    // ---- Shared static entry points for mixins ----

    public static void beginSharedTick(Object level, Consumer<Object> ticker) {
        SHARED.beginTick(level, ticker);
    }

    public static void enqueueShared(Object entity) {
        SHARED.enqueue(entity);
    }

    public static void finishSharedEnqueue() {
        SHARED.finishEnqueue();
    }

    public static int drainSharedSlice(Object level) {
        return SHARED.drainSlice(level, 0L);
    }

    public static int drainSharedSlice(Object level, long deadlineNs) {
        return SHARED.drainSlice(level, deadlineNs);
    }

    public static void clearShared() {
        SHARED.clear();
    }

    // ---- Core instance API (directly unit-testable without MC bootstrap) ----

    /**
     * Begins a new 20 Hz tick for {@code level}.
     * If leftover entities remain from the previous tick on the same level, they are flushed
     * immediately so no entity ever misses a tick. If the level changed, stale references are
     * discarded without ticking them against the wrong world.
     */
    @SuppressWarnings("unchecked")
    public void beginTick(Object level, Consumer<? super T> ticker) {
        if (this.activeLevel != level) {
            clear();
        } else if (this.cursor < this.pendingCount) {
            Consumer<? super T> flushWith = ticker != null ? ticker : (Consumer<? super T>) this.activeTicker;
            flushRemaining(level, flushWith);
        }
        this.activeLevel = level;
        this.activeTicker = (Consumer<Object>) ticker;
        this.pendingCount = 0;
        this.cursor = 0;
        this.sliceBudget = 0;
    }

    /** Queues one deferred entity into the reusable backing array. */
    public void enqueue(T entity) {
        if (entity == null) {
            return;
        }
        int count = this.pendingCount;
        Object[] buf = this.pending;
        if (count == buf.length) {
            Object[] grown = new Object[buf.length << 1];
            System.arraycopy(buf, 0, grown, 0, count);
            buf = grown;
            this.pending = grown;
        }
        buf[count] = entity;
        this.pendingCount = count + 1;
    }

    /** Finalizes the enqueue phase for this tick, computing the per-frame slice budget. */
    public void finishEnqueue() {
        if (this.pendingCount == 0) {
            this.sliceBudget = 0;
            return;
        }
        if (this.slices <= 1) {
            this.sliceBudget = this.pendingCount;
            flushRemaining(this.activeLevel, this.activeTicker);
            return;
        }
        this.sliceBudget = (this.pendingCount + this.slices - 1) / this.slices;
    }

    /** Drains up to one slice of queued entities using the ticker registered in {@link #beginTick}. */
    public int drainSlice(Object level) {
        return drainSlice(level, 0L);
    }

    /** Drains up to one slice of queued entities, stopping after {@code deadlineNs} (always >= 1 item). */
    public int drainSlice(Object level, long deadlineNs) {
        if (this.activeTicker == null) {
            return 0;
        }
        return drainSlice(level, this.activeTicker, deadlineNs);
    }

    /** Drains up to one slice ({@code sliceBudget}) of queued entities on {@code level}. */
    public int drainSlice(Object level, Consumer<? super T> ticker) {
        return drainSlice(level, ticker, 0L);
    }

    /**
     * Drains up to one slice ({@code sliceBudget}) of queued entities on {@code level}, stopping
     * early when {@code deadlineNs > 0 && System.nanoTime() >= deadlineNs} (always ticks >= 1 item
     * if any non-null entity is pending).
     */
    @SuppressWarnings("unchecked")
    public int drainSlice(Object level, Consumer<? super T> ticker, long deadlineNs) {
        if (this.cursor >= this.pendingCount) {
            return 0;
        }
        if (this.activeLevel != level || ticker == null) {
            clear();
            return 0;
        }
        int end = Math.min(this.cursor + this.sliceBudget, this.pendingCount);
        int drained = 0;
        Object[] buf = this.pending;
        while (this.cursor < end) {
            int idx = this.cursor++;
            T entity = (T) buf[idx];
            buf[idx] = null;
            if (entity != null) {
                drained++;
                ticker.accept(entity);
                if (deadlineNs > 0L && System.nanoTime() >= deadlineNs) {
                    break;
                }
            }
        }
        if (this.cursor >= this.pendingCount) {
            this.pendingCount = 0;
            this.cursor = 0;
            this.sliceBudget = 0;
        }
        return drained;
    }

    /** Flushes all remaining queued entities immediately on {@code level}. */
    @SuppressWarnings("unchecked")
    public int flushRemaining(Object level, Consumer<? super T> ticker) {
        if (this.cursor >= this.pendingCount) {
            return 0;
        }
        if (this.activeLevel != level || ticker == null) {
            clear();
            return 0;
        }
        int flushed = 0;
        Object[] buf = this.pending;
        while (this.cursor < this.pendingCount) {
            int idx = this.cursor++;
            T entity = (T) buf[idx];
            buf[idx] = null;
            if (entity != null) {
                flushed++;
                ticker.accept(entity);
            }
        }
        this.pendingCount = 0;
        this.cursor = 0;
        this.sliceBudget = 0;
        return flushed;
    }

    /** Clears all queued references and detaches the active level/ticker (safe on unload/disconnect). */
    public void clear() {
        Object[] buf = this.pending;
        for (int i = this.cursor; i < this.pendingCount; i++) {
            buf[i] = null;
        }
        this.pendingCount = 0;
        this.cursor = 0;
        this.sliceBudget = 0;
        this.activeLevel = null;
        this.activeTicker = null;
    }

    public int pendingCount() {
        return this.pendingCount;
    }

    public int remainingCount() {
        return Math.max(0, this.pendingCount - this.cursor);
    }

    public int cursor() {
        return this.cursor;
    }

    public int sliceBudget() {
        return this.sliceBudget;
    }

    public int slices() {
        return this.slices;
    }

    public Object activeLevel() {
        return this.activeLevel;
    }

    public boolean hasPending() {
        return this.cursor < this.pendingCount;
    }
}
