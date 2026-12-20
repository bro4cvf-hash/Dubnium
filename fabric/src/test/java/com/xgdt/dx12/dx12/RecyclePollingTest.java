package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RecyclePollingTest {

    @BeforeEach
    void setUp() {
        PerfClock.resetForTest();
    }

    @Test
    void skipsNewerSubmitsOnSameFrameOnly() {
        RecyclePolling polling = new RecyclePolling(() -> true);
        PerfClock.frame = 10L;

        assertFalse(polling.shouldSkipPoll(5L));
        polling.markPending(5L);

        assertFalse(polling.shouldSkipPoll(4L));
        assertTrue(polling.shouldSkipPoll(5L));
        assertTrue(polling.shouldSkipPoll(6L));
        assertTrue(polling.shouldSkipPoll(100L));

        // Next frame must always poll again.
        PerfClock.frame = 11L;
        assertFalse(polling.shouldSkipPoll(5L));
        assertFalse(polling.shouldSkipPoll(100L));
    }

    @Test
    void tracksLowestPendingSubmitWithinSameFrame() {
        RecyclePolling polling = new RecyclePolling(() -> true);
        PerfClock.frame = 3L;

        polling.markPending(20L);
        assertEquals(20L, polling.lowestPendingSubmit());
        assertFalse(polling.shouldSkipPoll(15L));

        polling.markPending(10L);
        assertEquals(10L, polling.lowestPendingSubmit());
        assertTrue(polling.shouldSkipPoll(10L));
        assertTrue(polling.shouldSkipPoll(15L));

        // Higher submit on the same frame must not raise the lowest watermark.
        polling.markPending(25L);
        assertEquals(10L, polling.lowestPendingSubmit());
        assertTrue(polling.shouldSkipPoll(10L));
    }

    @Test
    void newFrameReplacesWatermarkAndDisabledNeverSkips() {
        RecyclePolling polling = new RecyclePolling(() -> true);
        PerfClock.frame = 1L;
        polling.markPending(2L);

        PerfClock.frame = 2L;
        polling.markPending(50L);
        assertEquals(2L, polling.pendingFrame());
        assertEquals(50L, polling.lowestPendingSubmit());
        assertFalse(polling.shouldSkipPoll(49L));
        assertTrue(polling.shouldSkipPoll(50L));

        RecyclePolling disabled = new RecyclePolling(() -> false);
        disabled.markPending(1L);
        assertFalse(disabled.shouldSkipPoll(1L));
        assertFalse(disabled.shouldSkipPoll(999L));
    }
}
