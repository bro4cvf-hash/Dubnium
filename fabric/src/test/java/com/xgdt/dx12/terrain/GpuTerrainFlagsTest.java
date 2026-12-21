package com.xgdt.dx12.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GpuTerrainFlagsTest {

    @Test
    void frameFlagsMatchNativeHeaderBits() {
        assertEquals(1 << 5, GpuTerrainManager.FRAME_FLAG_ENABLE_RGSS);
        assertEquals(1 << 6, GpuTerrainManager.FRAME_FLAG_ENABLE_FADE_IN);
        assertEquals(0, GpuTerrainManager.buildFeatureFrameFlags(false, false));
        assertEquals(32, GpuTerrainManager.buildFeatureFrameFlags(true, false));
        assertEquals(64, GpuTerrainManager.buildFeatureFrameFlags(false, true));
        assertEquals(96, GpuTerrainManager.buildFeatureFrameFlags(true, true));
    }

    @Test
    void fadeInDurationIsInTargetWindow() {
        assertTrue(GpuTerrainManager.FADE_IN_DURATION_NS >= 250_000_000L);
        assertTrue(GpuTerrainManager.FADE_IN_DURATION_NS <= 350_000_000L);
    }

    @Test
    void computeFadeFactorClampsProperly() {
        long start = 1_000_000_000L;
        long dur = 300_000_000L;

        assertEquals(1.0f, GpuTerrainManager.computeFadeFactor(0L, start, dur));
        assertEquals(1.0f, GpuTerrainManager.computeFadeFactor(start, start, 0L));
        assertEquals(0.0f, GpuTerrainManager.computeFadeFactor(start, start, dur));
        assertEquals(0.0f, GpuTerrainManager.computeFadeFactor(start, start - 50L, dur));
        assertEquals(0.5f, GpuTerrainManager.computeFadeFactor(start, start + dur / 2L, dur), 1e-5f);
        assertEquals(1.0f, GpuTerrainManager.computeFadeFactor(start, start + dur, dur));
        assertEquals(1.0f, GpuTerrainManager.computeFadeFactor(start, start + dur * 2L, dur));
    }

    @Test
    void fadeFactorToBitsEncodesValidIeee754Floats() {
        assertEquals(0, GpuTerrainManager.fadeFactorToBits(-0.5f));
        assertEquals(0, GpuTerrainManager.fadeFactorToBits(0.0f));
        assertEquals(GpuTerrainManager.FADE_ONE_BITS, GpuTerrainManager.fadeFactorToBits(1.0f));
        assertEquals(GpuTerrainManager.FADE_ONE_BITS, GpuTerrainManager.fadeFactorToBits(1.5f));
        assertEquals(GpuTerrainManager.FADE_ONE_BITS, GpuTerrainManager.fadeFactorToBits(Float.NaN));
        assertEquals(GpuTerrainManager.FADE_ONE_BITS, GpuTerrainManager.fadeFactorToBits(Float.POSITIVE_INFINITY));
        assertEquals(Float.floatToRawIntBits(1.0f), GpuTerrainManager.FADE_ONE_BITS);

        int halfBits = GpuTerrainManager.fadeFactorToBits(0.5f);
        assertEquals(0.5f, Float.intBitsToFloat(halfBits));
    }
}
