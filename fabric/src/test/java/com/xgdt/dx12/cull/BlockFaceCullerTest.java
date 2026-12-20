package com.xgdt.dx12.cull;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlockFaceCullerTest {

    @Test
    void leafCullingDisabledNeverCulls() {
        assertFalse(BlockFaceCuller.evalLeafCull(false, false, true, true));
        assertFalse(BlockFaceCuller.evalLeafCull(false, true, true, true));
        assertFalse(BlockFaceCuller.evalLeafCull(false, true, false, true));
        assertFalse(BlockFaceCuller.evalLeafCull(false, true, false, false));
    }

    @Test
    void leafCullingSameSpeciesAlwaysCullsWhenEnabled() {
        assertTrue(BlockFaceCuller.evalLeafCull(true, false, true, true));
        assertTrue(BlockFaceCuller.evalLeafCull(true, true, true, true));
    }

    @Test
    void leafCullingCrossSpeciesRespectsFlagAndNeighborType() {
        assertTrue(BlockFaceCuller.evalLeafCull(true, true, false, true));
        assertFalse(BlockFaceCuller.evalLeafCull(true, true, false, false));
        assertFalse(BlockFaceCuller.evalLeafCull(true, false, false, true));
        assertFalse(BlockFaceCuller.evalLeafCull(true, false, false, false));
    }

    @Test
    void mangroveRootsCullsOnlyWhenMatchingWaterlogged() {
        assertTrue(BlockFaceCuller.evalMangroveRootsCull(true, true, false, false));
        assertTrue(BlockFaceCuller.evalMangroveRootsCull(true, true, true, true));
        assertFalse(BlockFaceCuller.evalMangroveRootsCull(true, true, true, false));
        assertFalse(BlockFaceCuller.evalMangroveRootsCull(true, true, false, true));
    }

    @Test
    void mangroveRootsDisabledOrNonRootNeverCulls() {
        assertFalse(BlockFaceCuller.evalMangroveRootsCull(false, true, false, false));
        assertFalse(BlockFaceCuller.evalMangroveRootsCull(false, true, true, true));
        assertFalse(BlockFaceCuller.evalMangroveRootsCull(true, false, false, false));
        assertFalse(BlockFaceCuller.evalMangroveRootsCull(true, false, true, true));
    }
}
