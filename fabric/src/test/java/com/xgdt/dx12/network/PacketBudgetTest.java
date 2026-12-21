package com.xgdt.dx12.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class PacketBudgetTest {

    @Test
    void resolveEnabledDefaultsTrueAndHandlesFalseOrZero() {
        assertTrue(PacketBudget.resolveEnabled(null));
        assertTrue(PacketBudget.resolveEnabled(""));
        assertTrue(PacketBudget.resolveEnabled("   "));
        assertTrue(PacketBudget.resolveEnabled("true"));
        assertTrue(PacketBudget.resolveEnabled("1"));
        assertFalse(PacketBudget.resolveEnabled("false"));
        assertFalse(PacketBudget.resolveEnabled("FALSE"));
        assertFalse(PacketBudget.resolveEnabled("0"));
        assertFalse(PacketBudget.resolveEnabled(" 0 "));
    }

    @Test
    void resolveBudgetNsParsesDisablesAndClamps() {
        assertEquals(750_000L, PacketBudget.resolveBudgetNs(null, 750L));
        assertEquals(750_000L, PacketBudget.resolveBudgetNs("invalid", 750L));
        assertEquals(0L, PacketBudget.resolveBudgetNs("0", 750L));
        assertEquals(0L, PacketBudget.resolveBudgetNs("-10", 750L));
        assertEquals(50_000L, PacketBudget.resolveBudgetNs("10", 750L));
        assertEquals(50_000_000L, PacketBudget.resolveBudgetNs("999999", 750L));
        assertEquals(1_250_000L, PacketBudget.resolveBudgetNs("1250", 750L));
    }

    @Test
    void resolveMaxDeferNsParsesAndClamps() {
        assertEquals(40_000_000L, PacketBudget.resolveMaxDeferNs(null, 40L));
        assertEquals(40_000_000L, PacketBudget.resolveMaxDeferNs("bad", 40L));
        assertEquals(5_000_000L, PacketBudget.resolveMaxDeferNs("1", 40L));
        assertEquals(500_000_000L, PacketBudget.resolveMaxDeferNs("2000", 40L));
        assertEquals(75_000_000L, PacketBudget.resolveMaxDeferNs("75", 40L));
    }

    @Test
    void disabledModeNeverStopsNonEmptyQueue() {
        PacketBudget budget = new PacketBudget(false, 100_000L, 40_000_000L);
        budget.beginDrain(0L);
        assertFalse(budget.shouldStop(false, 0L));
        assertFalse(budget.shouldStop(false, 100_000_000L));
        assertFalse(budget.isDeferring());
        assertEquals(2, budget.handledInCall());
    }

    @Test
    void alwaysHandlesAtLeastOnePacketAndStopsWhenBudgetExceeded() {
        PacketBudget budget = new PacketBudget(true, 500_000L, 40_000_000L);
        budget.beginDrain(0L);

        // Even if the first check happens far past the initial drainStartNs, handle at least 1 packet.
        assertFalse(budget.shouldStop(false, 1_000_000L));
        assertEquals(1, budget.handledInCall());
        assertFalse(budget.isDeferring());

        // Still within budget from first packet timestamp (1_000_000L).
        assertFalse(budget.shouldStop(false, 1_400_000L));
        assertEquals(2, budget.handledInCall());

        // Now elapsed == budgetNs -> stop FIFO and start starvation timer.
        assertTrue(budget.shouldStop(false, 1_500_000L));
        assertTrue(budget.isDeferring());
        assertEquals(1L, budget.deferredCalls());
    }

    @Test
    void starvationValveForceFlushesAfterMaxDeferAndResetsOnEmpty() {
        PacketBudget budget = new PacketBudget(true, 100_000L, 10_000_000L);

        // Initial defer starts at t = 0L (also tests zero timestamp edge case).
        budget.beginDrain(0L);
        assertFalse(budget.shouldStop(false, 0L));
        assertTrue(budget.shouldStop(false, 200_000L));
        assertTrue(budget.isDeferring());
        assertFalse(budget.isForceFlush());

        // Before maxDeferNs -> still budgets.
        budget.beginDrain(9_000_000L);
        assertFalse(budget.isForceFlush());
        assertFalse(budget.shouldStop(false, 9_000_000L));
        assertTrue(budget.shouldStop(false, 9_200_000L));

        // At/after maxDeferNs -> forceFlush bypasses budget until queue drains empty.
        budget.beginDrain(10_200_000L);
        assertTrue(budget.isForceFlush());
        assertFalse(budget.shouldStop(false, 10_200_000L));
        assertFalse(budget.shouldStop(false, 50_000_000L));

        // Draining empty resets starvation state.
        budget.onQueueEmpty();
        assertFalse(budget.isDeferring());
        assertFalse(budget.isForceFlush());

        // Next drain is budgeted again.
        budget.beginDrain(60_000_000L);
        assertFalse(budget.isForceFlush());
        assertFalse(budget.shouldStop(false, 60_000_000L));
        assertTrue(budget.shouldStop(false, 60_100_000L));
    }

    @Test
    void shouldStopTrueWithEmptyQueueResetsDeferState() {
        PacketBudget budget = new PacketBudget(true, 100_000L, 10_000_000L);
        budget.beginDrain(1_000_000L);
        assertFalse(budget.shouldStop(false, 1_000_000L));
        assertTrue(budget.shouldStop(false, 1_200_000L));
        assertTrue(budget.isDeferring());

        assertTrue(budget.shouldStop(true, 2_000_000L));
        assertFalse(budget.isDeferring());
        assertFalse(budget.isForceFlush());
    }
}
