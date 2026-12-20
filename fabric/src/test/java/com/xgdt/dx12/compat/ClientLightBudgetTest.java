package com.xgdt.dx12.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ClientLightBudgetTest {

    private ClientLightBudget budget;

    @BeforeEach
    void setUp() {
        budget = new ClientLightBudget();
    }

    @Test
    void runsWithinBudgetAndDefersOnceTwoMsExceeded() {
        long t0 = 1_000_000_000L;
        budget.beginFrame(1L);

        assertTrue(budget.shouldRun(t0, false));
        budget.recordSpend(1_200_000L, t0 + 1_200_000L);
        assertEquals(1_200_000L, budget.getFrameSpentNs());
        assertEquals(1L, budget.getExecutedCount());
        assertFalse(budget.isDeferred());

        // Still under 2 ms budget.
        assertTrue(budget.shouldRun(t0 + 1_300_000L, false));
        budget.recordSpend(900_000L, t0 + 2_200_000L);
        assertEquals(2_100_000L, budget.getFrameSpentNs());

        // Exceeds 2 ms budget on same frame -> defer.
        assertFalse(budget.shouldRun(t0 + 2_300_000L, false));
        assertTrue(budget.isDeferred());
        assertEquals(1L, budget.getDeferredCount());
        assertEquals(t0 + 2_300_000L, budget.getFirstDeferredNs());

        // New frame resets per-frame spend.
        budget.beginFrame(2L);
        assertEquals(0L, budget.getFrameSpentNs());
        assertTrue(budget.shouldRun(t0 + 16_000_000L, false));
    }

    @Test
    void defersOnTickFrames() {
        long t0 = 5_000_000_000L;
        assertTrue(budget.onFrameUpdate(1L, 10L, t0)); // first call initializes tickId
        budget.recordSpend(500_000L, t0 + 500_000L);

        // Tick advanced on frame 2 -> heavy tick frame defers.
        assertFalse(budget.onFrameUpdate(2L, 11L, t0 + 16_000_000L));
        assertTrue(budget.isDeferred());
        assertEquals(1L, budget.getDeferredCount());

        // Same tick on frame 3 -> allowed to run.
        assertTrue(budget.onFrameUpdate(3L, 11L, t0 + 24_000_000L));
        budget.recordSpend(400_000L, t0 + 24_400_000L);
        assertFalse(budget.isDeferred());
    }

    @Test
    void forcesFlushPastFiftyMsDelayEvenOnTickFrameOrOverBudget() {
        long t0 = 10_000_000_000L;
        budget.beginFrame(1L);
        budget.recordSpend(ClientLightBudget.BUDGET_NS, t0);

        // First deferral starts the 50 ms delay timer.
        assertFalse(budget.shouldRun(t0, true));
        assertEquals(1L, budget.getDeferredCount());
        assertEquals(0L, budget.getForcedFlushCount());

        // At 49.999 ms delay -> still deferred.
        assertFalse(budget.shouldRun(t0 + ClientLightBudget.MAX_DELAY_NS - 1L, true));
        assertEquals(2L, budget.getDeferredCount());
        assertEquals(0L, budget.getForcedFlushCount());

        // At 50 ms delay -> forced flush!
        assertTrue(budget.shouldRun(t0 + ClientLightBudget.MAX_DELAY_NS, true));
        assertEquals(1L, budget.getForcedFlushCount());

        // Executing clears the deferral timer.
        budget.recordSpend(3_000_000L, t0 + ClientLightBudget.MAX_DELAY_NS + 3_000_000L);
        assertFalse(budget.isDeferred());
        assertEquals(-1L, budget.getFirstDeferredNs());
    }

    @Test
    void resetClearsAllCountersAndTimers() {
        long t0 = 20_000_000_000L;
        budget.onFrameUpdate(1L, 5L, t0);
        budget.recordSpend(ClientLightBudget.BUDGET_NS, t0 + 1_000_000L);
        assertFalse(budget.onFrameUpdate(2L, 6L, t0 + 2_000_000L));

        budget.reset();

        assertEquals(0L, budget.getFrameSpentNs());
        assertEquals(-1L, budget.getFirstDeferredNs());
        assertEquals(-1L, budget.getLastRunNs());
        assertEquals(0L, budget.getExecutedCount());
        assertEquals(0L, budget.getDeferredCount());
        assertEquals(0L, budget.getForcedFlushCount());
        assertFalse(budget.isDeferred());
        assertTrue(budget.shouldRun(t0 + 100_000_000L, false));
    }

    @Test
    void modCompatFlagsSafeWithoutFabricLoader() {
        ModCompatFlags.resetForTest();
        assertFalse(ModCompatFlags.isModLoaded(""));
        assertFalse(ModCompatFlags.isModLoaded(null));
        assertFalse(ModCompatFlags.isScalableLuxLoaded());
        assertFalse(ModCompatFlags.isLambDynLightsLoaded());
        assertFalse(ModCompatFlags.isParticleCoreLoaded());
        assertFalse(ModCompatFlags.isXaeroLoaded());
        assertFalse(ModCompatFlags.isSkinLayers3dLoaded());
    }
}
