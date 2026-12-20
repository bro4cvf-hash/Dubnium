package com.xgdt.dx12.cull;

/**
 * Self-disabling profit gate for occlusion culling based on Polydium's GPU-wait meter math.
 *
 * <p>Pure-Java, zero-allocation, zero Minecraft dependencies so it can be unit-tested standalone.
 * Tracks frame time and GPU wait share over fixed {@link #WINDOW} nanosecond windows using an
 * exponential moving average ({@link #DECAY}). If culling fails to beat the baseline beyond the
 * {@link #NOISE} margin, it disables itself and backs off exponentially by {@code 2^failures}
 * (capped at {@link #MAX_FAILURES}) before probing again after {@link #PROBE_AT} windows.
 */
public final class GpuWaitMeter {

    /** Measurement window duration in nanoseconds (500 ms). */
    public static final long WINDOW = 500_000_000L;

    /** Exponential moving average retention factor. */
    public static final double DECAY = 0.95;

    /** Minimum GPU wait fraction (2%) required before culling is considered worth gating on. */
    public static final double MIN_WAIT = 0.02;

    /** Multiplier on {@link #NOISE} for steady-state no-gain regression detection. */
    public static final double NO_GAIN = 2.0;

    /** Base probe interval (in windows) before retrying culling after a failure. */
    public static final int PROBE_AT = 60;

    /** Relative frame-time noise margin (3%). */
    public static final double NOISE = 0.03;

    /** Maximum failure exponent for penalty backoff ({@code 2^MAX_FAILURES = 32}). */
    public static final int MAX_FAILURES = 5;

    private volatile boolean cullingEnabled = true;
    private volatile boolean settled = false;
    private volatile boolean probing = false;

    private boolean hasSample = false;
    private double baselineFrameNs = 0.0;
    private double emaFrameNs = 0.0;
    private double emaWaitRatio = 0.0;

    private long windowStartNs = 0L;
    private long windowFrames = 0L;
    private long windowFrameNs = 0L;
    private long windowWaitNs = 0L;

    private int failures = 0;
    private int probeCounter = 0;

    /**
     * Returns {@code true} when occlusion culling is currently profitable / enabled.
     * Safe to read lock-free from any thread.
     */
    public boolean cullingPays() {
        return cullingEnabled;
    }

    /** Returns {@code true} once at least one baseline measurement window has completed. */
    public boolean isSettled() {
        return settled;
    }

    /** Returns {@code true} while re-testing culling after a backoff interval. */
    public boolean isProbing() {
        return probing;
    }

    /** Returns the current consecutive failure count, clamped to {@code [0, MAX_FAILURES]}. */
    public int getFailures() {
        return failures;
    }

    /** Returns the current probe window counter while culling is disabled. */
    public int getProbeCounter() {
        return probeCounter;
    }

    /** Returns the current baseline average frame time in nanoseconds. */
    public double getBaselineFrameNs() {
        return baselineFrameNs;
    }

    /** Returns the smoothed frame time EMA in nanoseconds. */
    public double getEmaFrameNs() {
        return emaFrameNs;
    }

    /** Returns the smoothed GPU wait ratio EMA in {@code [0, 1]}. */
    public double getEmaWaitRatio() {
        return emaWaitRatio;
    }

    /**
     * Computes the exponential backoff multiplier {@code 2^clamped(failures, 0, MAX_FAILURES)}.
     */
    public static int penaltyBackoff(int failures) {
        int clamped = Math.max(0, Math.min(failures, MAX_FAILURES));
        return 1 << clamped;
    }

    /**
     * Returns the number of disabled windows to wait before probing culling again.
     * Scales {@link #PROBE_AT} by {@link #penaltyBackoff(int)}, capping at
     * {@code PROBE_AT * (1 << MAX_FAILURES)}.
     */
    public int probeThreshold() {
        return PROBE_AT * penaltyBackoff(failures);
    }

    /**
     * Records a single frame's duration and GPU wait time, evaluating the profit gate
     * whenever at least {@link #WINDOW} nanoseconds have elapsed.
     *
     * @param frameTimeNs frame duration in nanoseconds (ignored if {@code <= 0})
     * @param gpuWaitNs   GPU wait/stall time in nanoseconds (clamped to {@code [0, frameTimeNs]})
     * @param nowNs       monotonic timestamp in nanoseconds (e.g. {@link System#nanoTime()})
     */
    public void recordFrame(long frameTimeNs, long gpuWaitNs, long nowNs) {
        if (frameTimeNs <= 0L) {
            return;
        }
        if (windowStartNs == 0L) {
            windowStartNs = nowNs;
        }
        long clampedWaitNs = Math.max(0L, Math.min(gpuWaitNs, frameTimeNs));
        windowFrames++;
        windowFrameNs += frameTimeNs;
        windowWaitNs += clampedWaitNs;

        if ((nowNs - windowStartNs) < WINDOW) {
            return;
        }

        double avgFrameNs = (double) windowFrameNs / (double) windowFrames;
        double waitRatio = (double) windowWaitNs / (double) windowFrameNs;

        windowStartNs = nowNs;
        windowFrames = 0L;
        windowFrameNs = 0L;
        windowWaitNs = 0L;

        if (!hasSample) {
            hasSample = true;
            emaFrameNs = avgFrameNs;
            emaWaitRatio = waitRatio;
        } else {
            emaFrameNs = emaFrameNs * DECAY + avgFrameNs * (1.0 - DECAY);
            emaWaitRatio = emaWaitRatio * DECAY + waitRatio * (1.0 - DECAY);
        }

        evaluateWindow(avgFrameNs, waitRatio);
    }

    private void evaluateWindow(double avgFrameNs, double waitRatio) {
        if (!settled) {
            baselineFrameNs = emaFrameNs;
            settled = true;
            return;
        }

        if (cullingEnabled) {
            if (probing) {
                probing = false;
                if (avgFrameNs <= baselineFrameNs * (1.0 - NOISE)) {
                    // Culling beat the disabled baseline beyond noise margin.
                    failures = 0;
                    probeCounter = 0;
                    baselineFrameNs = emaFrameNs;
                } else {
                    // No meaningful gain: disable and increase exponential backoff.
                    cullingEnabled = false;
                    failures = Math.min(failures + 1, MAX_FAILURES);
                    probeCounter = 0;
                }
                return;
            }

            if (waitRatio < MIN_WAIT && avgFrameNs > baselineFrameNs * (1.0 + NOISE)) {
                // Negligible GPU wait and frame time regressed beyond noise margin.
                cullingEnabled = false;
                failures = Math.min(failures + 1, MAX_FAILURES);
                probeCounter = 0;
                return;
            }

            if (avgFrameNs >= baselineFrameNs * (1.0 + NOISE * NO_GAIN)) {
                // Sustained regression past NO_GAIN * NOISE margin.
                cullingEnabled = false;
                failures = Math.min(failures + 1, MAX_FAILURES);
                probeCounter = 0;
                return;
            }

            baselineFrameNs = baselineFrameNs * DECAY + avgFrameNs * (1.0 - DECAY);
        } else {
            probeCounter++;
            if (probeCounter >= probeThreshold()) {
                // Re-enable temporarily and snapshot the disabled baseline for comparison.
                cullingEnabled = true;
                probing = true;
                probeCounter = 0;
                baselineFrameNs = avgFrameNs;
            }
        }
    }

    /**
     * Resets all accumulated state back to the initial enabled, unsettled state.
     */
    public void reset() {
        cullingEnabled = true;
        settled = false;
        probing = false;
        hasSample = false;
        baselineFrameNs = 0.0;
        emaFrameNs = 0.0;
        emaWaitRatio = 0.0;
        windowStartNs = 0L;
        windowFrames = 0L;
        windowFrameNs = 0L;
        windowWaitNs = 0L;
        failures = 0;
        probeCounter = 0;
    }
}
