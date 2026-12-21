package com.xgdt.dx12.dx12;

import java.util.concurrent.locks.LockSupport;

/**
 * Low-jitter hybrid phase-locked frame pacer shared by {@code FramerateLimiterMixin}
 * and {@code MinecraftRunTickDebugMixin}.
 *
 * <p>MC 26.2 runs {@code Minecraft.tick()} (20 Hz, ~1.2–1.5 ms) inside {@code runTick()}
 * <em>before</em> {@code renderFrame()}, while vanilla calls {@code FramerateLimiter.limitDisplayFPS()}
 * near the <em>end</em> of {@code renderFrame()}. Sleeping before {@code tick()} runs pushes every
 * tick frame's {@code renderFrame()} HEAD and {@code Present()} late by the full tick duration
 * (e.g. {@code 8.33 ms + 1.45 ms = 9.78 ms -> 102 FPS} on a 120 FPS cap), pinning 1% / 0.1% lows
 * at ~102 FPS even on a 0.3 ms GPU.
 *
 * <p>Pacing immediately after {@code tick()} and before {@code sound/mouse/renderFrame()} absorbs
 * the entire tick duration into the idle wait while keeping input sampling fresh after wakeup.
 * {@code limitDisplayFPS()} is cancelled on paced frames to prevent double-sleeping.
 * Disable with {@code -Ddx12.preciseLimiter=0}.
 */
public final class PreciseFramePacer {
    public static final boolean ENABLED = !"0".equals(
        System.getProperty("dx12.preciseLimiter", System.getenv("DX12_PRECISE_LIMITER")));

    static final long ONE_SECOND_NS = 1_000_000_000L;
    static final long PARK_THRESHOLD_NS = 2_800_000L;
    static final long SPIN_CUSHION_MIN_NS = 1_500_000L;
    static final long SPIN_CUSHION_MAX_NS = 2_800_000L;
    static final long SPIN_CUSHION_HEADROOM_NS = 500_000L;

    private static final PreciseFramePacer INSTANCE = new PreciseFramePacer(
        System::nanoTime,
        LockSupport::parkNanos,
        Thread::onSpinWait);

    @FunctionalInterface
    interface ClockNs {
        long nowNs();
    }

    @FunctionalInterface
    interface ParkFn {
        void parkNanos(long nanos);
    }

    @FunctionalInterface
    interface SpinFn {
        void onSpinWait();
    }

    private final ClockNs clock;
    private final ParkFn park;
    private final SpinFn spin;

    private long lastTargetNs;
    private boolean hasTarget;
    private int lastLimit;
    private long spinCushionNs = SPIN_CUSHION_MIN_NS;
    private boolean pacedBeforeRender;

    PreciseFramePacer(ClockNs clock, ParkFn park, SpinFn spin) {
        this.clock = clock;
        this.park = park;
        this.spin = spin;
    }

    /** Called in {@code Minecraft.runTick()} immediately after {@code tick()}, before {@code renderFrame()}. */
    public static void paceBeforeRender(int framerateLimit) {
        if (Dx12Backend.isReflexActive()) {
            INSTANCE.reset(framerateLimit);
            return;
        }
        if (!ENABLED) {
            return;
        }
        INSTANCE.paceInternal(framerateLimit, true);
    }

    /**
     * Called at {@code FramerateLimiter.limitDisplayFPS(int)} HEAD.
     *
     * @return {@code true} if the caller should cancel vanilla's sleep.
     */
    public static boolean onLimitDisplayFPS(int framerateLimit) {
        if (Dx12Backend.isReflexActive()) {
            INSTANCE.reset(framerateLimit);
            return true;
        }
        if (!ENABLED) {
            return false;
        }
        return INSTANCE.consumeOrPace(framerateLimit);
    }

    void reset(int framerateLimit) {
        lastTargetNs = 0L;
        hasTarget = false;
        lastLimit = framerateLimit;
        pacedBeforeRender = false;
    }

    boolean consumeOrPace(int framerateLimit) {
        if (pacedBeforeRender) {
            pacedBeforeRender = false;
            return true;
        }
        paceInternal(framerateLimit, false);
        return true;
    }

    void paceInternal(int framerateLimit, boolean markPreRender) {
        pacedBeforeRender = markPreRender;
        if (framerateLimit <= 0 || framerateLimit >= 260) {
            lastTargetNs = 0L;
            hasTarget = false;
            lastLimit = framerateLimit;
            return;
        }

        final long frameNs = ONE_SECOND_NS / framerateLimit;
        long now = clock.nowNs();
        if (lastLimit != framerateLimit || !hasTarget) {
            lastLimit = framerateLimit;
            lastTargetNs = now;
            hasTarget = true;
            spinCushionNs = SPIN_CUSHION_MIN_NS;
            return;
        }

        final long targetNs = lastTargetNs + frameNs;
        long remaining = targetNs - now;
        while (remaining > 0L) {
            final long cushion = spinCushionNs;
            final long minPark = Math.max(PARK_THRESHOLD_NS, cushion + 500_000L);
            if (remaining > minPark && !Thread.currentThread().isInterrupted()) {
                final long parkFor = remaining - cushion;
                park.parkNanos(parkFor);
                now = clock.nowNs();
                final long overshoot = (remaining - (targetNs - now)) - parkFor;
                if (overshoot > cushion - 500_000L && overshoot < 25_000_000L) {
                    long adapted = Math.min(SPIN_CUSHION_MAX_NS, overshoot + SPIN_CUSHION_HEADROOM_NS);
                    if (adapted > spinCushionNs) {
                        spinCushionNs = adapted;
                    }
                }
            } else {
                spin.onSpinWait();
                now = clock.nowNs();
            }
            remaining = targetNs - now;
        }

        // Phase-lock when on time; reset cleanly after real stalls (>1 extra frame) to avoid bursts.
        lastTargetNs = (now - targetNs <= frameNs) ? targetNs : now;
    }

    long lastTargetNs() {
        return lastTargetNs;
    }

    int lastLimit() {
        return lastLimit;
    }
}
