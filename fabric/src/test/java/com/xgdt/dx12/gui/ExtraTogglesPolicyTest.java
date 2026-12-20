package com.xgdt.dx12.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtraTogglesPolicyTest {

    @Test
    void fogMasterDisabledAlwaysDisablesFog() {
        assertTrue(ExtraTogglesPolicy.shouldDisableFog(
            false, true, true, true, true, true, true,
            ExtraTogglesPolicy.DIM_OVERWORLD, ExtraTogglesPolicy.FLUID_NONE));
        assertTrue(ExtraTogglesPolicy.shouldDisableFog(
            false, true, true, true, true, true, true,
            ExtraTogglesPolicy.DIM_NETHER, ExtraTogglesPolicy.FLUID_LAVA));
        assertTrue(ExtraTogglesPolicy.shouldDisableFog(
            false, true, true, true, true, true, true,
            ExtraTogglesPolicy.DIM_END, ExtraTogglesPolicy.FLUID_WATER));
    }

    @Test
    void fogAllEnabledKeepsVanillaFog() {
        assertFalse(ExtraTogglesPolicy.shouldDisableFog(
            true, true, true, true, true, true, true,
            ExtraTogglesPolicy.DIM_OVERWORLD, ExtraTogglesPolicy.FLUID_NONE));
        assertFalse(ExtraTogglesPolicy.shouldDisableFog(
            true, true, true, true, true, true, true,
            ExtraTogglesPolicy.DIM_NETHER, ExtraTogglesPolicy.FLUID_NONE));
        assertFalse(ExtraTogglesPolicy.shouldDisableFog(
            true, true, true, true, true, true, true,
            ExtraTogglesPolicy.DIM_END, ExtraTogglesPolicy.FLUID_NONE));
        assertFalse(ExtraTogglesPolicy.shouldDisableFog(
            true, true, true, true, true, true, true,
            ExtraTogglesPolicy.DIM_OTHER, ExtraTogglesPolicy.FLUID_NONE));
    }

    @Test
    void fogDimensionTogglesAreIndependent() {
        assertTrue(ExtraTogglesPolicy.shouldDisableFog(
            true, false, true, true, true, true, true,
            ExtraTogglesPolicy.DIM_OVERWORLD, ExtraTogglesPolicy.FLUID_NONE));
        assertFalse(ExtraTogglesPolicy.shouldDisableFog(
            true, false, true, true, true, true, true,
            ExtraTogglesPolicy.DIM_NETHER, ExtraTogglesPolicy.FLUID_NONE));
        assertTrue(ExtraTogglesPolicy.shouldDisableFog(
            true, true, false, true, true, true, true,
            ExtraTogglesPolicy.DIM_NETHER, ExtraTogglesPolicy.FLUID_NONE));
        assertTrue(ExtraTogglesPolicy.shouldDisableFog(
            true, true, true, false, true, true, true,
            ExtraTogglesPolicy.DIM_END, ExtraTogglesPolicy.FLUID_NONE));
    }

    @Test
    void fogFluidTogglesOverrideDimensionSettings() {
        // Dimension fog disabled, but water fog enabled -> keep water fog.
        assertFalse(ExtraTogglesPolicy.shouldDisableFog(
            true, false, false, false, true, false, false,
            ExtraTogglesPolicy.DIM_OVERWORLD, ExtraTogglesPolicy.FLUID_WATER));
        // Dimension fog enabled, but water fog disabled -> disable water fog.
        assertTrue(ExtraTogglesPolicy.shouldDisableFog(
            true, true, true, true, false, true, true,
            ExtraTogglesPolicy.DIM_OVERWORLD, ExtraTogglesPolicy.FLUID_WATER));
        // Lava and powder snow follow the same precedence.
        assertTrue(ExtraTogglesPolicy.shouldDisableFog(
            true, true, true, true, true, false, true,
            ExtraTogglesPolicy.DIM_NETHER, ExtraTogglesPolicy.FLUID_LAVA));
        assertTrue(ExtraTogglesPolicy.shouldDisableFog(
            true, true, true, true, true, true, false,
            ExtraTogglesPolicy.DIM_OVERWORLD, ExtraTogglesPolicy.FLUID_POWDER_SNOW));
        assertFalse(ExtraTogglesPolicy.shouldDisableFog(
            true, false, false, false, false, true, false,
            ExtraTogglesPolicy.DIM_NETHER, ExtraTogglesPolicy.FLUID_LAVA));
        assertFalse(ExtraTogglesPolicy.shouldDisableFog(
            true, false, false, false, false, false, true,
            ExtraTogglesPolicy.DIM_OVERWORLD, ExtraTogglesPolicy.FLUID_POWDER_SNOW));
    }

    @Test
    void beaconBeamHeightClampsToSafeRange() {
        assertEquals(32, ExtraTogglesPolicy.clampBeaconBeamHeight(-100));
        assertEquals(32, ExtraTogglesPolicy.clampBeaconBeamHeight(0));
        assertEquals(32, ExtraTogglesPolicy.clampBeaconBeamHeight(31));
        assertEquals(32, ExtraTogglesPolicy.clampBeaconBeamHeight(32));
        assertEquals(128, ExtraTogglesPolicy.clampBeaconBeamHeight(128));
        assertEquals(512, ExtraTogglesPolicy.clampBeaconBeamHeight(512));
        assertEquals(512, ExtraTogglesPolicy.clampBeaconBeamHeight(1024));
    }

    @Test
    void beaconSegmentHeightClampsAndCullsAboveMaxHeight() {
        assertEquals(256, ExtraTogglesPolicy.computeClampedSegmentHeight(0, 1024, 256));
        assertEquals(10, ExtraTogglesPolicy.computeClampedSegmentHeight(50, 10, 256));
        assertEquals(156, ExtraTogglesPolicy.computeClampedSegmentHeight(100, 1024, 256));
        assertEquals(0, ExtraTogglesPolicy.computeClampedSegmentHeight(256, 100, 256));
        assertEquals(0, ExtraTogglesPolicy.computeClampedSegmentHeight(300, 100, 256));
        assertEquals(0, ExtraTogglesPolicy.computeClampedSegmentHeight(0, 0, 256));
        // Out-of-range maxHeight still respects [32, 512].
        assertEquals(32, ExtraTogglesPolicy.computeClampedSegmentHeight(0, 200, 4));
        assertEquals(512, ExtraTogglesPolicy.computeClampedSegmentHeight(0, 2000, 9999));
    }

    @Test
    void flatBiomeColorConstantsMatchSpec() {
        assertEquals(0x7FB238, ExtraTogglesPolicy.FLAT_GRASS_COLOR);
        assertEquals(0x59AE30, ExtraTogglesPolicy.FLAT_FOLIAGE_COLOR);
        assertEquals(0x3F76E4, ExtraTogglesPolicy.FLAT_WATER_COLOR);
    }
}
