package com.xgdt.dx12.dx12;

/**
 * Shared monotonic counters for per-frame, per-tick, and reload generation
 * invalidation across DirectXmod caches without per-call clock queries.
 */
public final class PerfClock {
    public static volatile long frame;
    public static volatile long tick;
    public static volatile int fontGeneration;
    public static volatile int resourceReloadGeneration;
    public static volatile long frameNowNs;

    private PerfClock() {}

    public static long advanceFrame() {
        frameNowNs = System.nanoTime();
        long next = frame + 1L;
        frame = next;
        return next;
    }

    public static long advanceTick() {
        long next = tick + 1L;
        tick = next;
        return next;
    }

    public static int bumpFontGeneration() {
        int next = fontGeneration + 1;
        fontGeneration = next;
        return next;
    }

    public static int bumpResourceReloadGeneration() {
        int next = resourceReloadGeneration + 1;
        resourceReloadGeneration = next;
        return next;
    }

    public static void resetForTest() {
        frame = 0L;
        tick = 0L;
        fontGeneration = 0;
        resourceReloadGeneration = 0;
        frameNowNs = 0L;
    }
}
