package com.xgdt.dx12.cull;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Pure-Java unit tests for Wave 3F terrain micro-culling helpers (no MC bootstrap required).
 */
class TerrainMicroCullTest {

    @Test
    void enclosedFluidRequiresEnabledNoOverrideAndAllSixSameNeighbors() {
        assertTrue(EnclosedFluidCuller.evalAllNeighborsSameFluid(true, false, true, true, true, true, true, true));

        assertFalse(EnclosedFluidCuller.evalAllNeighborsSameFluid(false, false, true, true, true, true, true, true));
        assertFalse(EnclosedFluidCuller.evalAllNeighborsSameFluid(true, true, true, true, true, true, true, true));

        assertFalse(EnclosedFluidCuller.evalAllNeighborsSameFluid(true, false, false, true, true, true, true, true));
        assertFalse(EnclosedFluidCuller.evalAllNeighborsSameFluid(true, false, true, false, true, true, true, true));
        assertFalse(EnclosedFluidCuller.evalAllNeighborsSameFluid(true, false, true, true, false, true, true, true));
        assertFalse(EnclosedFluidCuller.evalAllNeighborsSameFluid(true, false, true, true, true, false, true, true));
        assertFalse(EnclosedFluidCuller.evalAllNeighborsSameFluid(true, false, true, true, true, true, false, true));
        assertFalse(EnclosedFluidCuller.evalAllNeighborsSameFluid(true, false, true, true, true, true, true, false));
    }

    @Test
    void paneCapCullerMatchesExactVanillaTemplateBounds() {
        // Glass pane post: [7, 0, 7] -> [9, 16, 9]
        assertTrue(PaneCapCuller.isCullableCapBounds(7.0f, 0.0f, 7.0f, 9.0f, 16.0f, 9.0f));
        // Iron/copper bars post ends: flat caps at 0.001 and 15.999
        assertTrue(PaneCapCuller.isCullableCapBounds(7.0f, 0.001f, 7.0f, 9.0f, 0.001f, 9.0f));
        assertTrue(PaneCapCuller.isCullableCapBounds(7.0f, 15.999f, 7.0f, 9.0f, 15.999f, 9.0f));
        // Exact flat-cap thresholds
        assertTrue(PaneCapCuller.isCullableCapBounds(7.0f, 0.01f, 7.0f, 9.0f, 0.01f, 9.0f));
        assertTrue(PaneCapCuller.isCullableCapBounds(7.0f, 15.99f, 7.0f, 9.0f, 15.99f, 9.0f));

        // Outside flat-cap tolerance
        assertFalse(PaneCapCuller.isCullableCapBounds(7.0f, 0.02f, 7.0f, 9.0f, 0.02f, 9.0f));
        assertFalse(PaneCapCuller.isCullableCapBounds(7.0f, 15.98f, 7.0f, 9.0f, 15.98f, 9.0f));
        // Non-full non-flat middle box
        assertFalse(PaneCapCuller.isCullableCapBounds(7.0f, 2.0f, 7.0f, 9.0f, 14.0f, 9.0f));
        // Wrong X/Z footprint
        assertFalse(PaneCapCuller.isCullableCapBounds(6.0f, 0.0f, 7.0f, 9.0f, 16.0f, 9.0f));
        assertFalse(PaneCapCuller.isCullableCapBounds(7.0f, 0.0f, 7.0f, 10.0f, 16.0f, 9.0f));
        assertFalse(PaneCapCuller.isCullableCapBounds(7.0f, 0.0f, 8.0f, 9.0f, 16.0f, 9.0f));
    }

    @Test
    void paneCapCullerMatchesOnlyVanillaPaneAndBarsModels() {
        assertTrue(PaneCapCuller.isVanillaPaneOrBarsModel("minecraft:block/glass_pane_post"));
        assertTrue(PaneCapCuller.isVanillaPaneOrBarsModel("minecraft:block/white_stained_glass_pane_post"));
        assertTrue(PaneCapCuller.isVanillaPaneOrBarsModel("minecraft:block/iron_bars_post_ends"));
        assertTrue(PaneCapCuller.isVanillaPaneOrBarsModel("block/copper_bars_post_ends"));

        assertFalse(PaneCapCuller.isVanillaPaneOrBarsModel(null));
        assertFalse(PaneCapCuller.isVanillaPaneOrBarsModel(""));
        assertFalse(PaneCapCuller.isVanillaPaneOrBarsModel("custommod:block/glass_pane_post"));
        assertFalse(PaneCapCuller.isVanillaPaneOrBarsModel("custommod:block/iron_bars_post_ends"));
        assertFalse(PaneCapCuller.isVanillaPaneOrBarsModel("minecraft:block/glass_pane_side"));
        assertFalse(PaneCapCuller.isVanillaPaneOrBarsModel("minecraft:block/stone"));
    }

    @Test
    void fullCubeShapeCanonRespectsEpsilon() {
        double eps = FullCubeShapeCanon.EPSILON;

        assertTrue(FullCubeShapeCanon.isBoundsUnitCube(0.0, 0.0, 0.0, 1.0, 1.0, 1.0));
        assertTrue(FullCubeShapeCanon.isBoundsUnitCube(eps * 0.5, -eps * 0.5, eps * 0.5, 1.0 - eps * 0.5, 1.0 + eps * 0.5, 1.0));

        assertFalse(FullCubeShapeCanon.isBoundsUnitCube(eps * 2.0, 0.0, 0.0, 1.0, 1.0, 1.0));
        assertFalse(FullCubeShapeCanon.isBoundsUnitCube(0.0, -eps * 2.0, 0.0, 1.0, 1.0, 1.0));
        assertFalse(FullCubeShapeCanon.isBoundsUnitCube(0.0, 0.0, 0.0, 1.0 - eps * 2.0, 1.0, 1.0));
        assertFalse(FullCubeShapeCanon.isBoundsUnitCube(0.0, 0.0, 0.0, 1.0, 0.5, 1.0));
    }
}
