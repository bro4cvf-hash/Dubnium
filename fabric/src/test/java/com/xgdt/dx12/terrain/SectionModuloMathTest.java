package com.xgdt.dx12.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SectionModuloMathTest {

    @Test
    void fullRingWrapMatchesFloorModForAllSizes() {
        int[] sizes = {1, 17, 25, 33, 65};
        int[] centers = {0, 1, -1, 100, -100, 100000, -100000};
        for (int size : sizes) {
            int radius = size / 2;
            for (int center : centers) {
                int minCoord = center - radius;
                int minMod = Math.floorMod(minCoord, size);
                for (int offset = -2; offset < size + 2; offset++) {
                    int coord = minCoord + offset;
                    assertEquals(
                        Math.floorMod(coord, size),
                        SectionModuloMath.wrapInRange(coord, minCoord, minMod, size),
                        "size=" + size + " center=" + center + " coord=" + coord
                    );
                }
            }
        }
    }

    @Test
    void zeroAndNegativeCoordsMatchFloorMod() {
        int size = 33;
        int minCoord = -16;
        int minMod = Math.floorMod(minCoord, size);
        for (int coord = -50; coord <= 50; coord++) {
            assertEquals(
                Math.floorMod(coord, size),
                SectionModuloMath.wrapInRange(coord, minCoord, minMod, size)
            );
        }
        assertEquals(0, SectionModuloMath.wrapInRange(0, minCoord, minMod, size));
    }

    @Test
    void largeNegativeAndOverflowSafetyFallbackToFloorMod() {
        int size = 33;
        int[] minCoords = {Integer.MIN_VALUE, Integer.MIN_VALUE + 16, -1_000_000_000, 0, Integer.MAX_VALUE - size};
        int[] coords = {
            Integer.MIN_VALUE,
            Integer.MIN_VALUE + 1,
            Integer.MIN_VALUE + 16,
            Integer.MIN_VALUE + 32,
            -1_000_000_000,
            -1,
            0,
            1,
            Integer.MAX_VALUE - 32,
            Integer.MAX_VALUE
        };
        for (int minCoord : minCoords) {
            int minMod = Math.floorMod(minCoord, size);
            for (int coord : coords) {
                assertEquals(
                    Math.floorMod(coord, size),
                    SectionModuloMath.wrapInRange(coord, minCoord, minMod, size),
                    "minCoord=" + minCoord + " coord=" + coord
                );
            }
        }
    }

    @Test
    void singleElementRingAlwaysReturnsZero() {
        assertEquals(0, SectionModuloMath.wrapInRange(0, 0, 0, 1));
        assertEquals(0, SectionModuloMath.wrapInRange(-5, -5, 0, 1));
        assertEquals(0, SectionModuloMath.wrapInRange(Integer.MIN_VALUE, Integer.MIN_VALUE, 0, 1));
        assertEquals(0, SectionModuloMath.wrapInRange(Integer.MAX_VALUE, Integer.MAX_VALUE, 0, 1));
    }
}
