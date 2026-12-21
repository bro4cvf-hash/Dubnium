package com.xgdt.dx12.world;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Ensures biome tint blending always preserves opaque alpha (0xFFRRGGBB),
 * matching vanilla MC 26.2 ClientLevel.calculateBlockTint so tinted CUTOUT
 * (grass_block_side_overlay, foliage) and TRANSLUCENT (water) quads never drop to alpha 0.
 */
class BiomeBlendAlphaTest {
    @Test
    void radiusZeroPreservesOpaqueAlpha() {
        int[] out = new int[256];
        BiomeBlendBlur.computeLayer(0, 64, 0, 0, false, (x, y, z) -> 0x0079C05A, out);
        assertEquals(0xFF79C05A, out[0]);
        assertEquals(0xFF79C05A, out[255]);
    }

    @Test
    void uniformFastPathPreservesOpaqueAlpha() {
        int[] out = new int[256];
        BiomeBlendBlur.computeLayer(0, 64, 0, 2, true, (x, y, z) -> 0x003F76E4, out);
        assertEquals(0xFF3F76E4, out[0]);
        assertEquals(0xFF3F76E4, out[255]);
    }

    @Test
    void rgbBlurPreservesOpaqueAlpha() {
        int[] out = new int[256];
        BiomeBlendBlur.computeLayer(0, 64, 0, 2, false,
            (x, y, z) -> (x < 8) ? 0x0079C05A : 0x0091BD59, out);
        for (int c : out) {
            assertEquals(0xFF, (c >>> 24) & 0xFF);
        }
    }

    @Test
    void oklabBlurAndDecodePreserveOpaqueAlpha() {
        assertEquals(0xFF, (BiomeBlendOklab.decode(0.6f, -0.1f, 0.1f) >>> 24) & 0xFF);
        int[] out = new int[256];
        BiomeBlendBlur.computeLayer(0, 64, 0, 2, true,
            (x, y, z) -> (x < 8) ? 0x0079C05A : 0x0091BD59, out);
        for (int c : out) {
            assertEquals(0xFF, (c >>> 24) & 0xFF);
        }
    }
}
