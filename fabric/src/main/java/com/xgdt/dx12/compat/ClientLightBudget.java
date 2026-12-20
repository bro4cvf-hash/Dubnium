package com.xgdt.dx12.compat;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.PerfClock;

/**
 * Pure-Java client light update budgeter (Wave 6A).
 *
 * <p>Limits per-frame client light propagation time to {@link #BUDGET_NS} (2 ms) and defers
 * light updates on heavy tick frames, while guaranteeing a forced flush once any update has
 * been deferred for at least {@link #MAX_DELAY_NS} (50 ms) so lighting never stalls indefinitely.
 */
public final class ClientLightBudget {

    /** Per-frame client light update budget in nanoseconds (2 ms). */
    public static final long BUDGET_NS = 2_000_000L;

    /** Maximum allowable deferral window before forcing light execution (50 ms). */
    public static final long MAX_DELAY_NS = 50_000_000L;

    private static final ClientLightBudget INSTANCE = new ClientLightBudget();

    private long lastFrameId = Long.MIN_VALUE;
    private long lastTickId = Long.MIN_VALUE;
    private long frameSpentNs;
    private long firstDeferredNs = -1L;
    private long lastRunNs = -1L;
    private long executedCount;
    private long deferredCount;
    private long forcedFlushCount;

    public ClientLightBudget() {
    }

    public static ClientLightBudget getInstance() {
        return INSTANCE;
    }

    /**
     * Checks config gate and determines whether client light updates should run on the current
     * render frame.
     */
    public static boolean shouldRunCurrentFrame() {
        if (!Dx12Config.getInstance().isClientLightBudget()) {
            return true;
        }
        return INSTANCE.onFrameUpdate(PerfClock.frame, PerfClock.tick, System.nanoTime());
    }

    /**
     * Records wall-clock time spent running client light updates for the current frame.
     */
    public static void recordCurrentSpend(long startNs) {
        if (startNs == 0L) {
            return;
        }
        long nowNs = System.nanoTime();
        INSTANCE.recordSpend(nowNs - startNs, nowNs);
    }

    /**
     * Resets the per-frame spend accumulator when entering a new render frame.
     */
    public void beginFrame(long frameId) {
        if (frameId != this.lastFrameId) {
            this.lastFrameId = frameId;
            this.frameSpentNs = 0L;
        }
    }

    /**
     * Evaluates the budget using frame/tick counters and monotonic timestamp.
     *
     * @param frameId monotonic render frame counter
     * @param tickId  monotonic client tick counter
     * @param nowNs   current {@link System#nanoTime()} value
     * @return {@code true} if light updates should run now, {@code false} to defer
     */
    public boolean onFrameUpdate(long frameId, long tickId, long nowNs) {
        beginFrame(frameId);
        boolean isTickFrame = (this.lastTickId != Long.MIN_VALUE && tickId != this.lastTickId);
        this.lastTickId = tickId;
        return shouldRun(nowNs, isTickFrame);
    }

    /**
     * Core budget decision.
     *
     * @param nowNs       monotonic timestamp in nanoseconds
     * @param isTickFrame {@code true} when a client tick ran on this frame
     * @return {@code true} if light updates should execute now, {@code false} if deferred
     */
    public boolean shouldRun(long nowNs, boolean isTickFrame) {
        if (this.firstDeferredNs >= 0L && (nowNs - this.firstDeferredNs) >= MAX_DELAY_NS) {
            this.forcedFlushCount++;
            return true;
        }
        if (isTickFrame || this.frameSpentNs >= BUDGET_NS) {
            if (this.firstDeferredNs < 0L) {
                this.firstDeferredNs = nowNs;
            }
            this.deferredCount++;
            return false;
        }
        return true;
    }

    /**
     * Records light update execution time and clears any pending deferral timer.
     *
     * @param elapsedNs elapsed execution time in nanoseconds
     * @param nowNs     completion timestamp in nanoseconds
     */
    public void recordSpend(long elapsedNs, long nowNs) {
        if (elapsedNs > 0L) {
            this.frameSpentNs += elapsedNs;
        }
        this.firstDeferredNs = -1L;
        this.lastRunNs = nowNs;
        this.executedCount++;
    }

    public void reset() {
        this.lastFrameId = Long.MIN_VALUE;
        this.lastTickId = Long.MIN_VALUE;
        this.frameSpentNs = 0L;
        this.firstDeferredNs = -1L;
        this.lastRunNs = -1L;
        this.executedCount = 0L;
        this.deferredCount = 0L;
        this.forcedFlushCount = 0L;
    }

    public long getFrameSpentNs() {
        return this.frameSpentNs;
    }

    public long getFirstDeferredNs() {
        return this.firstDeferredNs;
    }

    public long getLastRunNs() {
        return this.lastRunNs;
    }

    public boolean isDeferred() {
        return this.firstDeferredNs >= 0L;
    }

    public long getExecutedCount() {
        return this.executedCount;
    }

    public long getDeferredCount() {
        return this.deferredCount;
    }

    public long getForcedFlushCount() {
        return this.forcedFlushCount;
    }
}
