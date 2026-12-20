package com.xgdt.dx12.cull;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GpuWaitMeterTest {

    private static final long BASE_FRAME_NS = 10_000_000L; // 10 ms

    /** Feeds one full 500 ms window worth of identical samples. */
    private static long feedWindow(GpuWaitMeter meter, long startNs, long frameNs, long waitNs) {
        long t = startNs;
        // Start window
        meter.recordFrame(frameNs, waitNs, t);
        // Complete window strictly past WINDOW
        t += GpuWaitMeter.WINDOW;
        meter.recordFrame(frameNs, waitNs, t);
        return t + 1_000_000L;
    }

    @Test
    void constantsMatchPolydiumSpec() {
        assertEquals(500_000_000L, GpuWaitMeter.WINDOW);
        assertEquals(0.95, GpuWaitMeter.DECAY);
        assertEquals(0.02, GpuWaitMeter.MIN_WAIT);
        assertEquals(2.0, GpuWaitMeter.NO_GAIN);
        assertEquals(60, GpuWaitMeter.PROBE_AT);
        assertEquals(0.03, GpuWaitMeter.NOISE);
        assertEquals(5, GpuWaitMeter.MAX_FAILURES);
    }

    @Test
    void settledBaselineSnapshotHappensAfterFirstWindow() {
        GpuWaitMeter meter = new GpuWaitMeter();
        assertTrue(meter.cullingPays());
        assertFalse(meter.isSettled());

        // Single frame before WINDOW elapses does not settle
        meter.recordFrame(BASE_FRAME_NS, 1_000_000L, 1_000L);
        assertFalse(meter.isSettled());
        assertTrue(meter.cullingPays());

        // Completing the first window establishes the baseline snapshot
        meter.recordFrame(BASE_FRAME_NS, 1_000_000L, 1_000L + GpuWaitMeter.WINDOW);
        assertTrue(meter.isSettled());
        assertTrue(meter.cullingPays());
        assertEquals(BASE_FRAME_NS, meter.getBaselineFrameNs(), 1.0);
        assertEquals(0.10, meter.getEmaWaitRatio(), 1e-6);
    }

    @Test
    void noiseMarginPreventsJitterDisabling() {
        GpuWaitMeter meter = new GpuWaitMeter();
        long t = feedWindow(meter, 1_000L, BASE_FRAME_NS, 100_000L); // 1% wait (< MIN_WAIT)
        assertTrue(meter.isSettled());

        // +2% jitter is inside NOISE (3%) -> culling stays enabled
        long insideNoiseFrameNs = (long) (BASE_FRAME_NS * (1.0 + GpuWaitMeter.NOISE * 0.67));
        t = feedWindow(meter, t, insideNoiseFrameNs, 100_000L);
        assertTrue(meter.cullingPays());
        assertEquals(0, meter.getFailures());

        // +4% regression with low wait (< MIN_WAIT) exceeds NOISE (3%) -> disables culling
        long outsideNoiseFrameNs = (long) (BASE_FRAME_NS * (1.0 + GpuWaitMeter.NOISE * 1.34));
        feedWindow(meter, t, outsideNoiseFrameNs, 100_000L);
        assertFalse(meter.cullingPays());
        assertEquals(1, meter.getFailures());
    }

    @Test
    void penaltyBackoffAndProbeAtCap() {
        assertEquals(1, GpuWaitMeter.penaltyBackoff(-1));
        assertEquals(1, GpuWaitMeter.penaltyBackoff(0));
        assertEquals(2, GpuWaitMeter.penaltyBackoff(1));
        assertEquals(4, GpuWaitMeter.penaltyBackoff(2));
        assertEquals(8, GpuWaitMeter.penaltyBackoff(3));
        assertEquals(16, GpuWaitMeter.penaltyBackoff(4));
        assertEquals(32, GpuWaitMeter.penaltyBackoff(5));
        assertEquals(32, GpuWaitMeter.penaltyBackoff(12)); // capped at 2^MAX_FAILURES

        GpuWaitMeter meter = new GpuWaitMeter();
        long t = feedWindow(meter, 1_000L, BASE_FRAME_NS, 500_000L); // 5% wait

        // Force repeated probe failures up to MAX_FAILURES
        long regressFrameNs = (long) (BASE_FRAME_NS * (1.0 + GpuWaitMeter.NOISE * GpuWaitMeter.NO_GAIN + 0.01));
        t = feedWindow(meter, t, regressFrameNs, 500_000L);
        assertFalse(meter.cullingPays());
        assertEquals(1, meter.getFailures());
        assertEquals(GpuWaitMeter.PROBE_AT * 2, meter.probeThreshold());

        for (int expectedFailures = 2; expectedFailures <= GpuWaitMeter.MAX_FAILURES + 2; expectedFailures++) {
            int threshold = meter.probeThreshold();
            // Advance threshold - 1 disabled windows: still disabled
            for (int i = 0; i < threshold - 1; i++) {
                t = feedWindow(meter, t, BASE_FRAME_NS, 500_000L);
                assertFalse(meter.cullingPays());
            }
            // Threshold window re-enables for probing
            t = feedWindow(meter, t, BASE_FRAME_NS, 500_000L);
            assertTrue(meter.cullingPays());
            assertTrue(meter.isProbing());

            // Probe window shows no improvement -> disables and increments failures up to cap
            t = feedWindow(meter, t, BASE_FRAME_NS, 500_000L);
            assertFalse(meter.cullingPays());
            assertFalse(meter.isProbing());
            assertEquals(Math.min(expectedFailures, GpuWaitMeter.MAX_FAILURES), meter.getFailures());
        }

        // Backoff cap is PROBE_AT * 2^MAX_FAILURES
        assertEquals(GpuWaitMeter.PROBE_AT * (1 << GpuWaitMeter.MAX_FAILURES), meter.probeThreshold());
    }

    @Test
    void successfulProbeResetsFailuresAndKeepsCullingEnabled() {
        GpuWaitMeter meter = new GpuWaitMeter();
        long t = feedWindow(meter, 1_000L, BASE_FRAME_NS, 100_000L);
        long regressFrameNs = (long) (BASE_FRAME_NS * 1.10);
        t = feedWindow(meter, t, regressFrameNs, 100_000L);
        assertFalse(meter.cullingPays());
        assertEquals(1, meter.getFailures());

        int threshold = meter.probeThreshold();
        for (int i = 0; i < threshold; i++) {
            t = feedWindow(meter, t, BASE_FRAME_NS, 500_000L);
        }
        assertTrue(meter.cullingPays());
        assertTrue(meter.isProbing());

        // Faster by 10% (well past NOISE margin) -> probe succeeds, failures reset
        long fasterFrameNs = (long) (BASE_FRAME_NS * 0.90);
        feedWindow(meter, t, fasterFrameNs, 500_000L);
        assertTrue(meter.cullingPays());
        assertFalse(meter.isProbing());
        assertEquals(0, meter.getFailures());
        assertEquals(GpuWaitMeter.PROBE_AT, meter.probeThreshold());
    }
}
