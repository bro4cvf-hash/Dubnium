package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

final class StaticBlockEntitySectionSkipTest {

    private static StaticBeSectionVerify.SectionState makeReadyState(Object meshList, int size) {
        StaticBeSectionVerify.SectionState s = new StaticBeSectionVerify.SectionState();
        s.allCovered = true;
        s.lastMeshList = meshList;
        s.lastMeshListSize = size;
        s.epoch = 3;
        s.storeEpoch = 7;
        s.xmasFlag = false;
        s.lastGlobalLightCounter = 10;
        s.lastGlobalLightFloor = 1;
        s.selfSectionKey = 100L;
        s.selfLightGen = 4;
        return s;
    }

    @Test
    void canSkipSectionEnforcesAllInvariants() {
        List<Object> list = List.of("a", "b");
        StaticBeSectionVerify.SectionState s = makeReadyState(list, 2);

        assertTrue(StaticBeSectionVerify.canSkipSection(s, true, false, list, 2, 3, 7, false, false, false));
        assertFalse(StaticBeSectionVerify.canSkipSection(s, false, false, list, 2, 3, 7, false, false, false));
        assertFalse(StaticBeSectionVerify.canSkipSection(s, true, true, list, 2, 3, 7, false, false, false));
        assertFalse(StaticBeSectionVerify.canSkipSection(s, true, false, list, 2, 3, 7, false, true, false));
        assertFalse(StaticBeSectionVerify.canSkipSection(s, true, false, list, 2, 3, 7, false, false, true));
        assertFalse(StaticBeSectionVerify.canSkipSection(s, true, false, new ArrayList<>(list), 2, 3, 7, false, false, false));
        assertFalse(StaticBeSectionVerify.canSkipSection(s, true, false, list, 3, 3, 7, false, false, false));
        assertFalse(StaticBeSectionVerify.canSkipSection(s, true, false, list, 2, 4, 7, false, false, false));
        assertFalse(StaticBeSectionVerify.canSkipSection(s, true, false, list, 2, 3, 8, false, false, false));
        assertFalse(StaticBeSectionVerify.canSkipSection(s, true, false, list, 2, 3, 7, true, false, false));

        s.invalidate();
        assertFalse(StaticBeSectionVerify.canSkipSection(s, true, false, list, 2, 3, 7, false, false, false));
    }

    @Test
    void lightValidFastPathAndNeighborFallback() {
        StaticBeSectionVerify.SectionState s = makeReadyState(Collections.emptyList(), 0);
        s.neighborSectionKeys = new long[] { 200L };
        s.neighborLightGens = new int[] { 9 };
        s.neighborCount = 1;

        // Global counter unchanged -> fast path succeeds without consulting genFn.
        assertTrue(StaticBeSectionVerify.isLightValid(s, 10, 1, false, k -> { throw new AssertionError("should not call"); }));

        // Global counter moved, self and neighbor gens match -> updates counter and keeps skipping.
        assertTrue(StaticBeSectionVerify.isLightValid(s, 11, 1, true, k -> k == 100L ? 4 : 9));
        assertEquals(11, s.lastGlobalLightCounter);

        // Global counter moved, fast light unusable -> must reject.
        assertFalse(StaticBeSectionVerify.isLightValid(s, 12, 1, false, k -> 0));

        // Neighbor gen changed (cross-border double chest light update) -> must reject.
        assertFalse(StaticBeSectionVerify.isLightValid(s, 12, 1, true, k -> k == 100L ? 4 : 10));

        // Self gen changed -> must reject.
        assertFalse(StaticBeSectionVerify.isLightValid(s, 12, 1, true, k -> k == 100L ? 5 : 9));
    }

    @Test
    void dynamicClearableRespectsGraceFrames() {
        // Still animating -> cannot clear even after grace period.
        assertFalse(StaticBeSectionVerify.isDynamicClearable(false, false, 100L, 10L));
        // Close event just fired (openness 0 before first tick) -> keep dynamic during grace window.
        assertFalse(StaticBeSectionVerify.isDynamicClearable(false, true, 12L, 10L));
        assertFalse(StaticBeSectionVerify.isDynamicClearable(false, true, 13L, 10L));
        // Grace period elapsed and idle -> clear.
        assertTrue(StaticBeSectionVerify.isDynamicClearable(false, true, 14L, 10L));
        // Removed -> clear immediately.
        assertTrue(StaticBeSectionVerify.isDynamicClearable(true, false, 10L, 10L));
    }
}
