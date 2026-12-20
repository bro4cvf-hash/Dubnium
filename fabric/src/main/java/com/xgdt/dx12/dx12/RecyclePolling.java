package com.xgdt.dx12.dx12;

import com.xgdt.dx12.config.Dx12Config;
import java.util.function.BooleanSupplier;

/**
 * Tracks the lowest in-flight submit index observed as still pending on the
 * current {@link PerfClock#frame} so newer submits can skip redundant fence
 * polls during the same frame (Polydium port).
 */
public final class RecyclePolling {
    private final BooleanSupplier enabled;
    private long pendingFrame = Long.MIN_VALUE;
    private long lowestPendingSubmit = Long.MAX_VALUE;

    public RecyclePolling() {
        this(RecyclePolling::isConfigEnabled);
    }

    public RecyclePolling(BooleanSupplier enabled) {
        if (enabled == null) {
            throw new IllegalArgumentException("enabled supplier must not be null");
        }
        this.enabled = enabled;
    }

    /**
     * Returns {@code true} when {@code submitIndex} is guaranteed to be at least
     * as new as an already-observed pending submit on the same frame.
     */
    public boolean shouldSkipPoll(long submitIndex) {
        if (!this.enabled.getAsBoolean()) {
            return false;
        }
        return this.pendingFrame == PerfClock.frame && submitIndex >= this.lowestPendingSubmit;
    }

    /**
     * Records that {@code submitIndex} is still pending on {@link PerfClock#frame}.
     */
    public void markPending(long submitIndex) {
        long currentFrame = PerfClock.frame;
        if (this.pendingFrame != currentFrame) {
            this.pendingFrame = currentFrame;
            this.lowestPendingSubmit = submitIndex;
        } else if (submitIndex < this.lowestPendingSubmit) {
            this.lowestPendingSubmit = submitIndex;
        }
    }

    public void reset() {
        this.pendingFrame = Long.MIN_VALUE;
        this.lowestPendingSubmit = Long.MAX_VALUE;
    }

    public long pendingFrame() {
        return this.pendingFrame;
    }

    public long lowestPendingSubmit() {
        return this.lowestPendingSubmit;
    }

    private static boolean isConfigEnabled() {
        try {
            Dx12Config cfg = Dx12Config.getInstance();
            return cfg != null && cfg.isRecyclePollingSkip();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
