package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class EntityTickProfilerTest {

    private static final class ClassA {}
    private static final class ClassB {}
    private static final class ClassC {}
    private static final class ClassD {}
    private static final class ClassE {}
    private static final class ClassF {}

    @Test
    void disabledProfilerDoesNotMutateOrLog() {
        List<String> logs = new ArrayList<>();
        EntityTickProfiler prof = new EntityTickProfiler(false, 1, 1L, logs::add);

        prof.record(ClassA.class, 500_000L);
        prof.record(ClassB.class, 1_500_000L);
        prof.onTickEnd(1_000_000_000L);
        prof.onTickEnd(5_000_000_000L);

        assertFalse(prof.isEnabled());
        assertEquals(0, prof.totalCalls());
        assertEquals(0L, prof.totalNs());
        assertEquals(0, prof.classCount());
        assertEquals(0L, prof.ticksSinceLog());
        assertTrue(logs.isEmpty());
        assertTrue(prof.topEntries(5).isEmpty());
    }

    @Test
    void ranksTop5SlowestClassesDescending() {
        List<String> logs = new ArrayList<>();
        EntityTickProfiler prof = new EntityTickProfiler(true, 200, 2_000_000_000L, logs::add);

        prof.record(ClassA.class, 100_000L);
        prof.record(ClassB.class, 600_000L);
        prof.record(ClassC.class, 200_000L);
        prof.record(ClassD.class, 400_000L);
        prof.record(ClassE.class, 300_000L);
        prof.record(ClassF.class, 500_000L);
        prof.record(ClassA.class, 50_000L);

        List<EntityTickProfiler.Entry> top = prof.topEntries(5);
        assertEquals(5, top.size());
        assertEquals(ClassB.class, top.get(0).entityClass());
        assertEquals(ClassF.class, top.get(1).entityClass());
        assertEquals(ClassD.class, top.get(2).entityClass());
        assertEquals(ClassE.class, top.get(3).entityClass());
        assertEquals(ClassC.class, top.get(4).entityClass());
        assertEquals(7, prof.totalCalls());
        assertEquals(2_150_000L, prof.totalNs());
    }

    @Test
    void logsAndResetsOnTickInterval() {
        List<String> logs = new ArrayList<>();
        EntityTickProfiler prof = new EntityTickProfiler(true, 200, 60_000_000_000L, logs::add);

        long t0 = 1_000_000_000L;
        for (int i = 0; i < 199; i++) {
            prof.record(ClassA.class, 10_000L);
            prof.onTickEnd(t0 + i * 50_000_000L);
        }
        assertTrue(logs.isEmpty());
        assertEquals(199, prof.totalCalls());

        prof.record(ClassB.class, 5_000_000L);
        prof.onTickEnd(t0 + 199 * 50_000_000L);

        assertEquals(1, logs.size());
        assertTrue(logs.get(0).contains("ClassB=5.00ms(1)"));
        assertTrue(logs.get(0).contains("ClassA=1.99ms(199)"));
        assertEquals(0, prof.totalCalls());
        assertEquals(0L, prof.totalNs());
        assertEquals(0, prof.classCount());
        assertEquals(0L, prof.ticksSinceLog());
    }

    @Test
    void logsAndResetsOnTimeInterval() {
        List<String> logs = new ArrayList<>();
        EntityTickProfiler prof = new EntityTickProfiler(true, 200, 2_000_000_000L, logs::add);

        prof.onTickEnd(1_000_000_000L);
        prof.record(ClassC.class, 1_250_000L);
        prof.onTickEnd(3_000_000_000L);

        assertEquals(1, logs.size());
        assertTrue(logs.get(0).contains("ClassC=1.25ms(1)"));
        assertEquals(0, prof.totalCalls());
    }

    @Test
    void resetClearsStateAndIgnoresInvalidSamples() {
        List<String> logs = new ArrayList<>();
        EntityTickProfiler prof = new EntityTickProfiler(true, 200, 2_000_000_000L, logs::add);

        prof.record(null, 100L);
        prof.record(ClassA.class, -5L);
        assertEquals(0, prof.totalCalls());

        prof.record(ClassA.class, 100L);
        assertEquals(1, prof.totalCalls());
        prof.reset();
        assertEquals(0, prof.totalCalls());
        assertEquals(0L, prof.totalNs());
        assertEquals(0, prof.classCount());
    }
}
