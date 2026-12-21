package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class PreciseFramePacerTest {
    private static final class FakeClock {
        long nowNs;
        int parks;
        int spins;
    }

    private static double percentileFps(long[] dtNs, double percentile) {
        long[] sorted = dtNs.clone();
        Arrays.sort(sorted);
        int idx = Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * percentile) - 1);
        return 1_000_000_000.0 / sorted[Math.max(0, idx)];
    }

    @Test
    void phaseLockedPostTickPacingAbsorbs20HzTicksAt120Fps() {
        final int frames = 1200; // 10 seconds at 120 FPS
        final int fpsCap = 120;
        final long renderNs = 350_000L; // 0.35 ms P3-native render time
        final long tickNs = 1_500_000L; // 1.50 ms 20 Hz game tick

        FakeClock clk = new FakeClock();
        PreciseFramePacer pacer = new PreciseFramePacer(
            () -> clk.nowNs,
            ns -> clk.nowNs += ns + 1_200_000L, // simulate Windows 1.2 ms parkNanos overshoot
            () -> clk.nowNs += 5_000L);

        long[] frameDtNs = new long[frames];
        long prevRenderStartNs = 0L;
        for (int i = 0; i < frames; i++) {
            // 20 Hz tick runs inside runTick() before renderFrame() (every 6th frame at 120 FPS).
            if (i % 6 == 0) {
                clk.nowNs += tickNs;
            } else {
                clk.nowNs += 50_000L;
            }
            pacer.paceInternal(fpsCap, true);
            long renderStartNs = clk.nowNs;
            if (i > 0) {
                frameDtNs[i] = renderStartNs - prevRenderStartNs;
            }
            prevRenderStartNs = renderStartNs;
            clk.nowNs += renderNs;
            // limitDisplayFPS at end of renderFrame must be consumed without double-sleeping.
            assertTrue(pacer.consumeOrPace(fpsCap));
        }

        long[] measured = Arrays.copyOfRange(frameDtNs, 1, frames);
        double avgMs = Arrays.stream(measured).average().orElse(0.0) / 1_000_000.0;
        double avgFps = 1000.0 / avgMs;
        double low1Fps = percentileFps(measured, 0.99);
        double low01Fps = percentileFps(measured, 0.999);

        assertTrue(avgFps >= 119.5 && avgFps <= 120.5, "avgFps=" + avgFps);
        assertTrue(low1Fps >= 118.0, "low1Fps=" + low1Fps);
        assertTrue(low01Fps >= 117.0, "low01Fps=" + low01Fps);
    }

    @Test
    void unlimitedCapSkipsClockAndSleep() {
        FakeClock clk = new FakeClock();
        PreciseFramePacer pacer = new PreciseFramePacer(
            () -> {
                throw new AssertionError("clock should not be queried at maxFps=260");
            },
            ns -> clk.parks++,
            () -> clk.spins++);
        pacer.paceInternal(260, true);
        assertEquals(0, clk.parks);
        assertEquals(0, clk.spins);
        assertEquals(0L, pacer.lastTargetNs());
        assertEquals(260, pacer.lastLimit());
    }

    @Test
    void dynamicCapChangeAndStallResetCleanly() {
        FakeClock clk = new FakeClock();
        PreciseFramePacer pacer = new PreciseFramePacer(
            () -> clk.nowNs,
            ns -> clk.nowNs += ns,
            () -> clk.nowNs += 5_000L);

        pacer.paceInternal(120, true);
        clk.nowNs += 200_000L;
        pacer.paceInternal(120, true);
        assertTrue(clk.nowNs >= 8_333_333L);

        // Simulate minimize / focus loss stall (> 1 frame late): must reset to now, no burst.
        clk.nowNs += 500_000_000L;
        long before = clk.nowNs;
        pacer.paceInternal(120, true);
        assertEquals(before, pacer.lastTargetNs());

        // Dynamic cap change from 120 -> 60 resets immediately without sleeping.
        clk.nowNs += 100_000L;
        before = clk.nowNs;
        pacer.paceInternal(60, true);
        assertEquals(before, pacer.lastTargetNs());
        assertEquals(60, pacer.lastLimit());
    }
}
