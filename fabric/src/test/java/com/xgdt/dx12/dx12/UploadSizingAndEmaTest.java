package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx12.dx12.Dx12TransientMemory.UboRingSizer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

class UploadSizingAndEmaTest {

    // --- UboRingSizer tests ---

    @Test
    void sizerStartsAtMinCapacity() {
        UboRingSizer sizer = new UboRingSizer();
        assertEquals(UboRingSizer.MIN_CAPACITY, sizer.currentCapacity());
        assertEquals(0, sizer.lowUsageFrames());
    }

    @Test
    void sizerGrowsToNextPowerOfTwoOnSpike() {
        UboRingSizer sizer = new UboRingSizer();
        long afterSmallSpike = sizer.recordFrameUsage(UboRingSizer.MIN_CAPACITY + 1L);
        assertEquals(4L * 1024L * 1024L, afterSmallSpike);
        assertEquals(0, sizer.lowUsageFrames());

        long afterBigSpike = sizer.recordFrameUsage(6_000_000L);
        assertEquals(8L * 1024L * 1024L, afterBigSpike);
        assertEquals(0, sizer.lowUsageFrames());
    }

    @Test
    void sizerClampsAtMaxCapacity() {
        UboRingSizer sizer = new UboRingSizer();
        long afterHuge = sizer.recordFrameUsage(UboRingSizer.MAX_CAPACITY * 4L);
        assertEquals(UboRingSizer.MAX_CAPACITY, afterHuge);
        assertEquals(UboRingSizer.MAX_CAPACITY, sizer.recordFrameUsage(Long.MAX_VALUE));
    }

    @Test
    void sizerShrinksOnlyAfterFullHysteresisWindow() {
        UboRingSizer sizer = new UboRingSizer(4L * 1024L * 1024L);
        long lowUsage = 1024L * 1024L; // exactly 1/4 of 4MB

        for (int i = 0; i < UboRingSizer.SHRINK_HYSTERESIS_FRAMES - 1; i++) {
            assertEquals(4L * 1024L * 1024L, sizer.recordFrameUsage(lowUsage));
        }
        assertEquals(UboRingSizer.SHRINK_HYSTERESIS_FRAMES - 1, sizer.lowUsageFrames());

        // 3600th low frame shrinks by exactly one PoT step to SHRINK_FLOOR_KEEP_CAP (2MB) and resets counter.
        assertEquals(UboRingSizer.SHRINK_FLOOR_KEEP_CAP, sizer.recordFrameUsage(lowUsage));
        assertEquals(0, sizer.lowUsageFrames());

        // <= 2MB stays sticky during active gameplay, never shrinking further even with zero usage.
        for (int i = 0; i < UboRingSizer.SHRINK_HYSTERESIS_FRAMES * 2; i++) {
            assertEquals(UboRingSizer.SHRINK_FLOOR_KEEP_CAP, sizer.recordFrameUsage(0L));
        }
        assertEquals(0, sizer.lowUsageFrames());

        // A sizer initialized below MIN_CAPACITY (2MB) clamps to MIN_CAPACITY and never shrinks.
        UboRingSizer smallSizer = new UboRingSizer(1024L * 1024L);
        for (int i = 0; i < UboRingSizer.SHRINK_HYSTERESIS_FRAMES * 2; i++) {
            assertEquals(UboRingSizer.MIN_CAPACITY, smallSizer.recordFrameUsage(0L));
        }
    }

    @Test
    void sizerResetsHysteresisOnBriefModerateUsage() {
        UboRingSizer sizer = new UboRingSizer(4L * 1024L * 1024L);
        long lowUsage = 512L * 1024L;
        long moderateUsage = 1200L * 1024L; // > 1/4 of 4MB

        for (int i = 0; i < UboRingSizer.SHRINK_HYSTERESIS_FRAMES - 10; i++) {
            sizer.recordFrameUsage(lowUsage);
        }
        assertEquals(4L * 1024L * 1024L, sizer.recordFrameUsage(moderateUsage));
        assertEquals(0, sizer.lowUsageFrames());

        // Needs a fresh full window to shrink.
        for (int i = 0; i < UboRingSizer.SHRINK_HYSTERESIS_FRAMES - 1; i++) {
            assertEquals(4L * 1024L * 1024L, sizer.recordFrameUsage(lowUsage));
        }
        assertEquals(UboRingSizer.SHRINK_FLOOR_KEEP_CAP, sizer.recordFrameUsage(lowUsage));
    }

    @Test
    void nextPow2HandlesEdgeCasesWithoutOverflow() {
        assertEquals(1L, UboRingSizer.nextPow2(-100L));
        assertEquals(1L, UboRingSizer.nextPow2(0L));
        assertEquals(1L, UboRingSizer.nextPow2(1L));
        assertEquals(2L, UboRingSizer.nextPow2(2L));
        assertEquals(4L, UboRingSizer.nextPow2(3L));
        assertEquals(4L, UboRingSizer.nextPow2(4L));
        assertEquals(256L * 1024L, UboRingSizer.nextPow2(256L * 1024L));
        assertEquals(512L * 1024L, UboRingSizer.nextPow2(256L * 1024L + 1L));
        assertEquals(1L << 62, UboRingSizer.nextPow2(1L << 62));
        assertEquals(1L << 62, UboRingSizer.nextPow2(Long.MAX_VALUE));
    }

    // --- EmaUploadBudget tests (uses reflection since EmaUploadBudget is package-private in terrain pkg) ---

    private static final class BudgetHarness {
        final Object instance;
        final Method onFrameStart;
        final Method getBudgetNs;
        final Method getMaxUploads;
        final Method getEmaFrameNs;
        final long minBudgetNs;
        final long maxBudgetNs;
        final long maxDtClampNs;

        BudgetHarness(long baseBudgetNs, int baseMaxUploads, double targetFps, boolean enabled) throws Exception {
            Class<?> cls = Class.forName("com.xgdt.dx12.terrain.GpuTerrainManager$EmaUploadBudget");
            Constructor<?> ctor = cls.getDeclaredConstructor(long.class, int.class, double.class, boolean.class);
            ctor.setAccessible(true);
            this.instance = ctor.newInstance(baseBudgetNs, baseMaxUploads, targetFps, enabled);
            this.onFrameStart = cls.getDeclaredMethod("onFrameStart", long.class);
            this.onFrameStart.setAccessible(true);
            this.getBudgetNs = cls.getDeclaredMethod("getBudgetNs");
            this.getBudgetNs.setAccessible(true);
            this.getMaxUploads = cls.getDeclaredMethod("getMaxUploads");
            this.getMaxUploads.setAccessible(true);
            this.getEmaFrameNs = cls.getDeclaredMethod("getEmaFrameNs");
            this.getEmaFrameNs.setAccessible(true);
            Method getMin = cls.getDeclaredMethod("getMinBudgetNs");
            getMin.setAccessible(true);
            Method getMax = cls.getDeclaredMethod("getMaxBudgetNs");
            getMax.setAccessible(true);
            Field clampField = cls.getDeclaredField("MAX_DT_CLAMP_NS");
            clampField.setAccessible(true);
            this.minBudgetNs = (long) getMin.invoke(instance);
            this.maxBudgetNs = (long) getMax.invoke(instance);
            this.maxDtClampNs = clampField.getLong(null);
        }

        void frame(long nowNs) throws Exception {
            onFrameStart.invoke(instance, nowNs);
        }

        long budgetNs() throws Exception {
            return (long) getBudgetNs.invoke(instance);
        }

        int maxUploads() throws Exception {
            return (int) getMaxUploads.invoke(instance);
        }

        double emaFrameNs() throws Exception {
            return (double) getEmaFrameNs.invoke(instance);
        }
    }

    @Test
    void emaSteadyStateHoldsBaseBudget() throws Exception {
        long baseBudget = 650_000L;
        int baseUploads = 6;
        double targetFps = 250.0; // 4ms exact target
        long frameDt = 4_000_000L;
        BudgetHarness h = new BudgetHarness(baseBudget, baseUploads, targetFps, true);

        long t = 1_000_000_000L;
        h.frame(t);
        for (int i = 0; i < 20; i++) {
            t += frameDt;
            h.frame(t);
        }
        assertEquals(baseBudget, h.budgetNs());
        assertEquals(baseUploads, h.maxUploads());
    }

    @Test
    void emaClampsAltTabTenSecondOutlier() throws Exception {
        long baseBudget = 650_000L;
        BudgetHarness h = new BudgetHarness(baseBudget, 6, 250.0, true);

        long t = 1_000_000_000L;
        h.frame(t); // initialize lastFrameStartNs
        double initialEma = h.emaFrameNs(); // 4ms

        // 10s alt-tab spike should be clamped to MAX_DT_CLAMP_NS (100ms).
        t += 10_000_000_000L;
        h.frame(t);

        double expectedEma = 0.125 * h.maxDtClampNs + 0.875 * initialEma;
        assertEquals(expectedEma, h.emaFrameNs(), 1.0);
    }

    @Test
    void emaUnderBudgetBoostCapsAtTwoX() throws Exception {
        long baseBudget = 650_000L;
        int baseUploads = 6;
        // 30 fps => 33.33ms target; 3ms actual => huge headroom (+30ms) with frameCapNs=1.5ms >= maxBudgetNs
        BudgetHarness h = new BudgetHarness(baseBudget, baseUploads, 30.0, true);

        long t = 1_000_000_000L;
        h.frame(t);
        for (int i = 0; i < 40; i++) {
            t += 3_000_000L;
            h.frame(t);
        }
        assertEquals(baseBudget * 2L, h.budgetNs());
        assertEquals(h.maxBudgetNs, h.budgetNs());
        assertEquals(baseUploads * 2, h.maxUploads());
    }

    @Test
    void emaHighFpsDoesNotStarveBatchedUploads() throws Exception {
        long baseBudget = 650_000L;
        int baseUploads = 6;
        // 3665 fps => ~273 us frame time against 240 fps (4.167 ms) target.
        // Fast frames must drain chunk upload bursts in clean batches instead of throttling to 1/frame.
        BudgetHarness h = new BudgetHarness(baseBudget, baseUploads, 240.0, true);

        long t = 1_000_000_000L;
        h.frame(t);
        for (int i = 0; i < 60; i++) {
            t += 273_000L;
            h.frame(t);
        }
        assertTrue(h.budgetNs() >= baseBudget && h.budgetNs() <= h.maxBudgetNs,
                "Expected healthy high-FPS batch budget, got " + h.budgetNs());
        assertTrue(h.maxUploads() >= baseUploads && h.maxUploads() <= baseUploads * 2,
                "Expected batched high-FPS upload cap, got " + h.maxUploads());
    }

    @Test
    void emaOverBudgetBackoffFloorsAt20PercentAndOneUpload() throws Exception {
        long baseBudget = 650_000L;
        int baseUploads = 6;
        BudgetHarness h = new BudgetHarness(baseBudget, baseUploads, 240.0, true);

        long t = 1_000_000_000L;
        h.frame(t);
        for (int i = 0; i < 40; i++) {
            t += 20_000_000L; // 50 fps while targeting 240 fps
            h.frame(t);
        }
        long expectedFloor = Math.max(80_000L, (long) (baseBudget * 0.20));
        assertEquals(expectedFloor, h.budgetNs());
        assertEquals(h.minBudgetNs, h.budgetNs());
        assertTrue(h.maxUploads() >= 1 && h.maxUploads() < baseUploads);

        // Even with baseMaxUploads = 1, adaptiveMaxUploads must stay >= 1.
        BudgetHarness tiny = new BudgetHarness(baseBudget, 1, 240.0, true);
        long tt = 1_000_000_000L;
        tiny.frame(tt);
        for (int i = 0; i < 40; i++) {
            tt += 50_000_000L;
            tiny.frame(tt);
        }
        assertEquals(1, tiny.maxUploads());
    }

    @Test
    void emaDisabledPassesThroughBaseValues() throws Exception {
        long baseBudget = 650_000L;
        int baseUploads = 6;
        BudgetHarness h = new BudgetHarness(baseBudget, baseUploads, 240.0, false);

        long t = 1_000_000_000L;
        h.frame(t);
        for (int i = 0; i < 20; i++) {
            t += 50_000_000L;
            h.frame(t);
        }
        assertEquals(baseBudget, h.budgetNs());
        assertEquals(baseUploads, h.maxUploads());
    }
}
