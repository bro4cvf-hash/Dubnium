package com.xgdt.dx12.gui.mixinhelp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

class GuiDepthBoundsIndexTest {

    private static boolean bruteForceIntersects(int[] rects, int count, int bl, int bt, int br, int bb) {
        for (int i = 0; i < count; i++) {
            int o = i * 4;
            if (rects[o] < br && rects[o + 2] > bl && rects[o + 1] < bb && rects[o + 3] > bt) {
                return true;
            }
        }
        return false;
    }

    @Test
    void matchesBruteForceAcrossRandomAndNegativeRects() {
        GuiDepthBoundsIndex index = new GuiDepthBoundsIndex();
        Random rng = new Random(0x51A7E2L);
        int count = 200;
        int[] rects = new int[count * 4];
        index.resetDepth(0);
        for (int i = 0; i < count; i++) {
            int l = rng.nextInt(1600) - 400;
            int t = rng.nextInt(1000) - 300;
            int r = l + rng.nextInt(180);
            int b = t + rng.nextInt(120);
            rects[i * 4] = l;
            rects[i * 4 + 1] = t;
            rects[i * 4 + 2] = r;
            rects[i * 4 + 3] = b;
            index.addRect(0, l, t, r, b);
        }
        assertEquals(count, index.rectCount(0));

        for (int q = 0; q < 2000; q++) {
            int bl = rng.nextInt(1800) - 500;
            int bt = rng.nextInt(1200) - 400;
            int br = bl + rng.nextInt(200);
            int bb = bt + rng.nextInt(150);
            boolean expected = bruteForceIntersects(rects, count, bl, bt, br, bb);
            assertEquals(expected, index.intersectsDepth(0, bl, bt, br, bb),
                "Mismatch for query [" + bl + "," + bt + "," + br + "," + bb + "]");
        }
    }

    @Test
    void handlesDegenerateAndExtremeCoordinateRects() {
        GuiDepthBoundsIndex index = new GuiDepthBoundsIndex();
        index.resetDepth(1);
        index.addRect(1, 50, 50, 50, 60); // zero width strictly inside [40,40,80,80]
        assertTrue(index.intersectsDepth(1, 40, 40, 80, 80));
        assertFalse(index.intersectsDepth(1, 50, 40, 80, 80)); // strict boundary does not intersect

        index.resetDepth(2);
        index.addRect(2, -1_000_000, -1_000_000, 1_000_000, 1_000_000);
        assertTrue(index.intersectsDepth(2, 10, 10, 20, 20));
        assertEquals(0x00000000FFFFFFFFL, GuiDepthBoundsIndex.computeMask64(Integer.MIN_VALUE, 0, Integer.MAX_VALUE, 100));
        assertEquals(-1L, GuiDepthBoundsIndex.computeMask64(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE));
    }

    @Test
    void isolatesDepthsAndResetsCleanly() {
        GuiDepthBoundsIndex index = new GuiDepthBoundsIndex();
        index.resetDepth(0);
        index.addRect(0, 0, 0, 16, 16);
        index.resetDepth(3);
        index.addRect(3, 100, 100, 120, 120);

        assertTrue(index.intersectsDepth(0, 8, 8, 24, 24));
        assertFalse(index.intersectsDepth(0, 100, 100, 120, 120));
        assertFalse(index.intersectsDepth(3, 0, 0, 16, 16));
        assertTrue(index.intersectsDepth(3, 110, 110, 130, 130));
        assertFalse(index.intersectsDepth(2, 0, 0, 200, 200));

        index.resetDepth(0);
        assertEquals(0, index.rectCount(0));
        assertFalse(index.intersectsDepth(0, 0, 0, 16, 16));
    }
}
