package com.xgdt.dx12.network;

/**
 * Pure-Java FIFO time budget for {@code PacketProcessor.processQueuedPackets()}.
 *
 * <p>Single-threaded per {@code PacketProcessor} instance (no locks). Always handles at least
 * one packet per call and includes a bounded catch-up valve that raises the drain budget
 * by {@code catchupMult} once continuous deferral exceeds {@code maxDeferNs}.
 */
public final class PacketBudget {

    public static final long DEFAULT_BUDGET_US = 750L;
    public static final long MIN_BUDGET_US = 50L;
    public static final long MAX_BUDGET_US = 50_000L;

    public static final long DEFAULT_MAX_DEFER_MS = 40L;
    public static final long MIN_MAX_DEFER_MS = 5L;
    public static final long MAX_MAX_DEFER_MS = 500L;

    public static final int DEFAULT_CATCHUP_MULT = 3;
    public static final int MIN_CATCHUP_MULT = 1;
    public static final int MAX_CATCHUP_MULT = 8;

    public static final int DEFAULT_CHECK_MASK = 7;

    public static final long SLOW_PACKET_NS = 100_000L;

    public static final boolean ENABLED = resolveEnabled(System.getProperty("dx12.packetBudget"));
    public static final long DEFAULT_BUDGET_NS = resolveBudgetNs(
            System.getProperty("dx12.packetBudgetUs"), DEFAULT_BUDGET_US);
    public static final long DEFAULT_MAX_DEFER_NS = resolveMaxDeferNs(
            System.getProperty("dx12.packetMaxDeferMs"), DEFAULT_MAX_DEFER_MS);
    public static final int CATCHUP_MULT = resolveCatchupMult(
            System.getProperty("dx12.packetCatchupMult"), DEFAULT_CATCHUP_MULT);
    public static final int CHECK_MASK = resolveCheckMask(
            System.getProperty("dx12.packetCheckMask"), DEFAULT_CHECK_MASK);
    public static final int CHECK_SHIFT = Integer.bitCount(CHECK_MASK);

    private final boolean enabled;
    private final long budgetNs;
    private final long maxDeferNs;
    private final int catchupMult;

    private long drainStartNs;
    private long deferStartNs;
    private long effectiveBudgetNs;
    private boolean deferring;
    private boolean catchupActive;
    private int handledInCall;
    private long deferredCalls;

    public PacketBudget() {
        this(ENABLED, DEFAULT_BUDGET_NS, DEFAULT_MAX_DEFER_NS, CATCHUP_MULT);
    }

    public PacketBudget(boolean enabled, long budgetNs, long maxDeferNs) {
        this(enabled, budgetNs, maxDeferNs, CATCHUP_MULT);
    }

    public PacketBudget(boolean enabled, long budgetNs, long maxDeferNs, int catchupMult) {
        this.enabled = enabled;
        this.budgetNs = budgetNs;
        this.maxDeferNs = maxDeferNs;
        this.catchupMult = Math.max(MIN_CATCHUP_MULT, Math.min(MAX_CATCHUP_MULT, catchupMult));
        this.effectiveBudgetNs = budgetNs;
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

    public static int resolveCatchupMult(String prop, int defaultMult) {
        int mult = defaultMult;
        if (prop != null && !prop.isBlank()) {
            try {
                mult = Integer.parseInt(prop.trim());
            } catch (NumberFormatException ignored) {
                mult = defaultMult;
            }
        }
        return Math.max(MIN_CATCHUP_MULT, Math.min(MAX_CATCHUP_MULT, mult));
    }

    public static int resolveCheckMask(String prop, int defaultMask) {
        int val = defaultMask;
        if (prop != null && !prop.isBlank()) {
            try {
                val = Integer.parseInt(prop.trim());
            } catch (NumberFormatException ignored) {
                val = defaultMask;
            }
        }
        if (val <= 0) {
            return 0;
        }
        if (val >= 31) {
            return 31;
        }
        if (val >= 15) {
            return 15;
        }
        if (val >= 7) {
            return 7;
        }
        if (val >= 3) {
            return 3;
        }
        return 1;
    }

    public static boolean isSlowPacket(long elapsedNs) {
        return elapsedNs >= SLOW_PACKET_NS;
    }

    private static long safeMultiply(long base, int mult) {
        if (base <= 0L || mult <= 1) {
            return base;
        }
        return base > Long.MAX_VALUE / mult ? Long.MAX_VALUE : base * mult;
    }

    public void beginDrain(long nowNs) {
        this.handledInCall = 0;
        this.drainStartNs = nowNs;
        this.catchupActive = this.deferring && (nowNs - this.deferStartNs >= this.maxDeferNs);
        this.effectiveBudgetNs = this.catchupActive
                ? safeMultiply(this.budgetNs, this.catchupMult)
                : this.budgetNs;
    }

    public void onQueueEmpty() {
        this.drainStartNs = 0L;
        this.deferStartNs = 0L;
        this.deferring = false;
        this.catchupActive = false;
        this.effectiveBudgetNs = this.budgetNs;
    }

    /**
     * Returns {@code true} if the drain loop should stop (either queue is empty or budget hit).
     */
    public boolean shouldStop(boolean queueActuallyEmpty, long nowNs) {
        if (queueActuallyEmpty) {
            onQueueEmpty();
            return true;
        }
        if (!this.enabled || this.budgetNs <= 0L) {
            this.handledInCall++;
            return false;
        }
        if (this.handledInCall == 0) {
            this.drainStartNs = nowNs;
            this.handledInCall = 1;
            return false;
        }
        if (nowNs - this.drainStartNs < this.effectiveBudgetNs) {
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

    public long effectiveBudgetNs() {
        return this.effectiveBudgetNs;
    }

    public int catchupMult() {
        return this.catchupMult;
    }

    public boolean isCatchupActive() {
        return this.catchupActive;
    }
}
