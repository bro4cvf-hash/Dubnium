package com.xgdt.dx12.dx12;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PerfClockTest {

    @BeforeEach
    void setUp() {
        PerfClock.resetForTest();
        ReloadInvalidationHook.clearForTest();
    }

    @Test
    void advanceFrameIncrementsAndUpdatesFrameNowNs() {
        long before = System.nanoTime();
        long f1 = PerfClock.advanceFrame();
        long t1 = PerfClock.frameNowNs;
        long f2 = PerfClock.advanceFrame();
        long t2 = PerfClock.frameNowNs;
        long after = System.nanoTime();

        assertEquals(1L, f1);
        assertEquals(2L, f2);
        assertEquals(2L, PerfClock.frame);
        assertTrue(t1 >= before);
        assertTrue(t2 >= t1);
        assertTrue(t2 <= after);
    }

    @Test
    void advanceTickAndGenerationBumpsAreMonotonic() {
        assertEquals(1L, PerfClock.advanceTick());
        assertEquals(2L, PerfClock.advanceTick());
        assertEquals(2L, PerfClock.tick);

        assertEquals(1, PerfClock.bumpFontGeneration());
        assertEquals(2, PerfClock.bumpFontGeneration());
        assertEquals(2, PerfClock.fontGeneration);

        assertEquals(1, PerfClock.bumpResourceReloadGeneration());
        assertEquals(2, PerfClock.bumpResourceReloadGeneration());
        assertEquals(2, PerfClock.resourceReloadGeneration);

        PerfClock.resetForTest();
        assertEquals(0L, PerfClock.frame);
        assertEquals(0L, PerfClock.tick);
        assertEquals(0, PerfClock.fontGeneration);
        assertEquals(0, PerfClock.resourceReloadGeneration);
        assertEquals(0L, PerfClock.frameNowNs);
    }

    @Test
    void notifyResourceReloadBumpsBothGenerationsAndRunsBothListenerLists() {
        AtomicInteger resourceCalls = new AtomicInteger();
        AtomicInteger fontCalls = new AtomicInteger();

        ReloadInvalidationHook.onResourceReload(null);
        ReloadInvalidationHook.onFontReload(null);
        ReloadInvalidationHook.onResourceReload(resourceCalls::incrementAndGet);
        ReloadInvalidationHook.onFontReload(fontCalls::incrementAndGet);

        ReloadInvalidationHook.notifyResourceReload();

        assertEquals(1, PerfClock.resourceReloadGeneration);
        assertEquals(1, PerfClock.fontGeneration);
        assertEquals(1, resourceCalls.get());
        assertEquals(1, fontCalls.get());
    }

    @Test
    void notifyFontReloadBumpsOnlyFontGenerationAndRunsOnlyFontListeners() {
        AtomicInteger resourceCalls = new AtomicInteger();
        AtomicInteger fontCalls = new AtomicInteger();

        ReloadInvalidationHook.onResourceReload(resourceCalls::incrementAndGet);
        ReloadInvalidationHook.onFontReload(fontCalls::incrementAndGet);

        ReloadInvalidationHook.notifyFontReload();

        assertEquals(0, PerfClock.resourceReloadGeneration);
        assertEquals(1, PerfClock.fontGeneration);
        assertEquals(0, resourceCalls.get());
        assertEquals(1, fontCalls.get());
    }

    @Test
    void listenerExceptionDoesNotStopSubsequentListeners() {
        AtomicInteger afterResource = new AtomicInteger();
        AtomicInteger afterFont = new AtomicInteger();

        ReloadInvalidationHook.onResourceReload(() -> {
            throw new RuntimeException("boom-resource");
        });
        ReloadInvalidationHook.onResourceReload(afterResource::incrementAndGet);

        ReloadInvalidationHook.onFontReload(() -> {
            throw new IllegalStateException("boom-font");
        });
        ReloadInvalidationHook.onFontReload(afterFont::incrementAndGet);

        ReloadInvalidationHook.notifyResourceReload();

        assertEquals(1, afterResource.get());
        assertEquals(1, afterFont.get());
        assertEquals(1, PerfClock.resourceReloadGeneration);
        assertEquals(1, PerfClock.fontGeneration);

        ReloadInvalidationHook.clearForTest();
        ReloadInvalidationHook.notifyResourceReload();
        assertEquals(1, afterResource.get());
        assertEquals(1, afterFont.get());
        assertEquals(2, PerfClock.resourceReloadGeneration);
        assertEquals(2, PerfClock.fontGeneration);
    }
}
