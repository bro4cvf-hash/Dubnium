package com.xgdt.dx12.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class BlockEntityLightCacheTest {

    @BeforeEach
    void setUp() {
        BlockEntityLightCache.reset();
    }

    @Test
    void packAndUnpackSectionCoordsHandlesPositiveZeroAndNegativeValues() {
        int[][] samples = {
            {0, 0, 0},
            {1, 1, 1},
            {-1, -1, -1},
            {-1234, -64, 5678},
            {BlockEntityLightCache.MIN_SECTION_XZ, BlockEntityLightCache.MIN_SECTION_Y, BlockEntityLightCache.MAX_SECTION_XZ},
            {BlockEntityLightCache.MAX_SECTION_XZ, BlockEntityLightCache.MAX_SECTION_Y - 1, BlockEntityLightCache.MIN_SECTION_XZ}
        };

        for (int[] s : samples) {
            long packed = BlockEntityLightCache.packSection(s[0], s[1], s[2]);
            assertEquals(0L, packed & 0xFFFL, "Lower 12 bits must stay zero for section keys");
            assertEquals(s[0], BlockEntityLightCache.unpackSectionX(packed));
            assertEquals(s[1], BlockEntityLightCache.unpackSectionY(packed));
            assertEquals(s[2], BlockEntityLightCache.unpackSectionZ(packed));
            assertTrue(BlockEntityLightCache.isInRange(s[0], s[1], s[2]));
        }

        assertFalse(BlockEntityLightCache.isInRange(0, BlockEntityLightCache.MIN_SECTION_Y - 1, 0));
        assertFalse(BlockEntityLightCache.isInRange(0, BlockEntityLightCache.MAX_SECTION_Y, 0));
        assertFalse(BlockEntityLightCache.isInRange(BlockEntityLightCache.MIN_SECTION_XZ - 1, 0, 0));
        assertFalse(BlockEntityLightCache.isInRange(0, 0, BlockEntityLightCache.MAX_SECTION_XZ + 1));
    }

    @Test
    void packBlockEncodesLocalOffsetWithoutCorruptingSectionCoords() {
        long a = BlockEntityLightCache.packBlock(-17, -3, 31);
        long b = BlockEntityLightCache.packBlock(-18, -3, 31);
        assertNotEquals(a, b);
        assertEquals(-2, BlockEntityLightCache.unpackSectionX(a));
        assertEquals(-1, BlockEntityLightCache.unpackSectionY(a));
        assertEquals(1, BlockEntityLightCache.unpackSectionZ(a));
        assertEquals(BlockEntityLightCache.unpackSectionX(a), BlockEntityLightCache.unpackSectionX(b));
        assertEquals(BlockEntityLightCache.unpackSectionY(a), BlockEntityLightCache.unpackSectionY(b));
        assertEquals(BlockEntityLightCache.unpackSectionZ(a), BlockEntityLightCache.unpackSectionZ(b));
    }

    @Test
    void invalidateAroundBumpsExact3x3x3Neighborhood() {
        BlockEntityLightCache.invalidateAround(5, 4, -7);
        int expectedGen = BlockEntityLightCache.getCounter();
        assertEquals(1, expectedGen);
        assertEquals(27, BlockEntityLightCache.getSectionMapSize());

        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    assertEquals(expectedGen, BlockEntityLightCache.getGeneration(5 + dx, 4 + dy, -7 + dz));
                }
            }
        }

        // Sections at Chebyshev distance 2 must remain at floor (0).
        assertEquals(0, BlockEntityLightCache.getGeneration(7, 4, -7));
        assertEquals(0, BlockEntityLightCache.getGeneration(3, 4, -7));
        assertEquals(0, BlockEntityLightCache.getGeneration(5, 6, -7));
        assertEquals(0, BlockEntityLightCache.getGeneration(5, 2, -7));
        assertEquals(0, BlockEntityLightCache.getGeneration(5, 4, -5));
        assertEquals(0, BlockEntityLightCache.getGeneration(5, 4, -9));
    }

    @Test
    void forgetChunkRemovesOnlyTargetColumnSections() {
        int cx = -3;
        int cz = 9;
        for (int sy = BlockEntityLightCache.MIN_SECTION_Y; sy < BlockEntityLightCache.MAX_SECTION_Y; sy += 16) {
            BlockEntityLightCache.putGenerationForTest(cx, sy, cz, 42);
            BlockEntityLightCache.putGenerationForTest(cx + 1, sy, cz, 42);
        }
        BlockEntityLightCache.putGenerationForTest(cx, BlockEntityLightCache.MAX_SECTION_Y - 1, cz, 42);

        BlockEntityLightCache.forgetChunk(cx, cz);

        for (int sy = BlockEntityLightCache.MIN_SECTION_Y; sy < BlockEntityLightCache.MAX_SECTION_Y; sy++) {
            assertEquals(BlockEntityLightCache.getFloor(), BlockEntityLightCache.getGeneration(cx, sy, cz));
        }
        assertEquals(42, BlockEntityLightCache.getGeneration(cx + 1, 0, cz));
    }

    @Test
    void cachedLightHitsUntilSectionInvalidatedOrReset() {
        int x = 35;
        int y = 64;
        int z = -19;
        int light = 0x00F000A0;

        assertEquals(-1, BlockEntityLightCache.getCachedLight(x, y, z));
        BlockEntityLightCache.putCachedLight(x, y, z, light);
        assertEquals(light, BlockEntityLightCache.getCachedLight(x, y, z));

        // Invalidating a neighbor section includes (x>>4, y>>4, z>>4) in the 3x3x3 bump.
        BlockEntityLightCache.invalidateAround((x >> 4) + 1, y >> 4, z >> 4);
        assertEquals(-1, BlockEntityLightCache.getCachedLight(x, y, z));

        BlockEntityLightCache.putCachedLight(x, y, z, light);
        assertEquals(light, BlockEntityLightCache.getCachedLight(x, y, z));

        BlockEntityLightCache.reset();
        assertEquals(-1, BlockEntityLightCache.getCachedLight(x, y, z));
        assertEquals(0, BlockEntityLightCache.getCounter());
        assertEquals(0, BlockEntityLightCache.getFloor());
        assertEquals(0, BlockEntityLightCache.getSectionMapSize());
        assertEquals(0, BlockEntityLightCache.getLightCacheSize());
    }

    @Test
    void overflowClearsMapsAndBumpsFloor() {
        int fillCount = BlockEntityLightCache.LIMIT - 10;
        for (int i = 0; i < fillCount; i++) {
            int sx = i & 0x3FF;
            int sz = i >>> 10;
            BlockEntityLightCache.putGenerationForTest(sx, 0, sz, 1);
        }
        BlockEntityLightCache.putCachedLight(16, 0, 16, 0x00C00080);
        assertEquals(fillCount, BlockEntityLightCache.getSectionMapSize());
        assertEquals(1, BlockEntityLightCache.getLightCacheSize());
        assertEquals(0, BlockEntityLightCache.getFloor());

        // Adding a 3x3x3 neighborhood (27) would exceed LIMIT, triggering floor rollover.
        BlockEntityLightCache.invalidateAround(10, 0, 10);

        assertEquals(0, BlockEntityLightCache.getSectionMapSize());
        assertEquals(0, BlockEntityLightCache.getLightCacheSize());
        assertTrue(BlockEntityLightCache.getFloor() > 0);
        assertEquals(BlockEntityLightCache.getFloor(), BlockEntityLightCache.getGeneration(0, 0, 0));
        assertEquals(-1, BlockEntityLightCache.getCachedLight(16, 0, 16));
    }
}
