package com.xgdt.dx12.network;

/**
 * Pure-Java FIFO time budget for {@code PacketProcessor.processQueuedPackets()}.
 *
 * <p>Single-threaded per {@code PacketProcessor} instance (no locks). Always handles at least
 * one packet per call and includes a starvation valve so deferred packets are force-flushed
 * once continuous deferral exceeds {@code maxDeferNs}.
 */
public final class PacketBudget {

    public static final long DEFAULT_BUDGET_US = 750L;
    public static final long MIN_BUDGET_US = 50L;
    public static final long MAX_BUDGET_US = 50_000L;

    public static final long DEFAULT_MAX_DEFER_MS = 40L;
    public static final long MIN_MAX_DEFER_MS = 5L;
    public static final long MAX_MAX_DEFER_MS = 500L;

    public static final boolean ENABLED = resolveEnabled(System.getProperty("dx12.packetBudget"));
    public static final long DEFAULT_BUDGET_NS = resolveBudgetNs(
            System.getProperty("dx12.packetBudgetUs"), DEFAULT_BUDGET_US);
    public static final long DEFAULT_MAX_DEFER_NS = resolveMaxDeferNs(
            System.getProperty("dx12.packetMaxDeferMs"), DEFAULT_MAX_DEFER_MS);

    private final boolean enabled;
    private final long budgetNs;
    private final long maxDeferNs;

    private long drainStartNs;
    private long deferStartNs;
    private boolean deferring;
    private int handledInCall;
    private boolean forceFlush;
    private long deferredCalls;

    public PacketBudget() {
        this(ENABLED, DEFAULT_BUDGET_NS, DEFAULT_MAX_DEFER_NS);
    }

    public PacketBudget(boolean enabled, long budgetNs, long maxDeferNs) {
        this.enabled = enabled;
        this.budgetNs = budgetNs;
        this.maxDeferNs = maxDeferNs;
    }

    public static boolean resolveEnabled(String prop) {
        if (prop == null || prop.isBlank()) {
            return true;
        }
        String normalized = prop.trim();
        return !"false".equalsIgnoreCase(normalized) && !"0".equals(normalized);
    }

    public static long resolveBudgetNs(String prop, long defaultUs) {
        long us = defaultUs;
        if (prop != null && !prop.isBlank()) {
            try {
                us = Long.parseLong(prop.trim());
            } catch (NumberFormatException ignored) {
                us = defaultUs;
            }
        }
        if (us <= 0L) {
            return 0L;
        }
        long clampedUs = Math.max(MIN_BUDGET_US, Math.min(MAX_BUDGET_US, us));
        return clampedUs * 1_000L;
    }

    public static long resolveMaxDeferNs(String prop, long defaultMs) {
        long ms = defaultMs;
        if (prop != null && !prop.isBlank()) {
            try {
                ms = Long.parseLong(prop.trim());
            } catch (NumberFormatException ignored) {
                ms = defaultMs;
            }
        }
        long clampedMs = Math.max(MIN_MAX_DEFER_MS, Math.min(MAX_MAX_DEFER_MS, ms));
        return clampedMs * 1_000_000L;
    }

    public void beginDrain(long nowNs) {
        this.handledInCall = 0;
        this.drainStartNs = nowNs;
        this.forceFlush = this.deferring && (nowNs - this.deferStartNs >= this.maxDeferNs);
    }

    public void onQueueEmpty() {
        this.drainStartNs = 0L;
        this.deferStartNs = 0L;
        this.deferring = false;
        this.forceFlush = false;
    }

    /**
     * Returns {@code true} if the drain loop should stop (either queue is empty or budget hit).
     */
    public boolean shouldStop(boolean queueActuallyEmpty, long nowNs) {
        if (queueActuallyEmpty) {
            onQueueEmpty();
            return true;
        }
        if (!this.enabled || this.budgetNs <= 0L || this.forceFlush) {
            this.handledInCall++;
            return false;
        }
        if (this.handledInCall == 0) {
            this.drainStartNs = nowNs;
            this.handledInCall = 1;
            return false;
        }
        if (nowNs - this.drainStartNs < this.budgetNs) {
            this.handledInCall++;
            return false;
        }
        this.deferredCalls++;
        if (!this.deferring) {
            this.deferring = true;
            this.deferStartNs = nowNs;
        }
        return true;
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public long budgetNs() {
        return this.budgetNs;
    }

    public long maxDeferNs() {
        return this.maxDeferNs;
    }

    public int handledInCall() {
        return this.handledInCall;
    }

    public long deferredCalls() {
        return this.deferredCalls;
    }

    public boolean isDeferring() {
        return this.deferring;
    }

    public boolean isForceFlush() {
        return this.forceFlush;
    }
}
