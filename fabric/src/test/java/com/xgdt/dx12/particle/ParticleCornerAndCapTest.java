package com.xgdt.dx12.particle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Pure JUnit 5 unit tests for Wave 4A particle reservoir acceptance math and
 * 4-corner quaternion cache hit/miss math (no Minecraft bootstrap required).
 */
class ParticleCornerAndCapTest {

    private static final int SOFT_CAP = 2048;
    private static final int HARD_CAP = 6000;
    private static final float EPS = 1e-5f;

    // Mirrors ParticlePerfMixin#dx12$nextXorShift32
    private static int nextXorShift32(int state) {
        int x = state != 0 ? state : 0x9E3779B9;
        x ^= x << 13;
        x ^= x >>> 17;
        x ^= x << 5;
        return x;
    }

    // Mirrors ParticlePerfMixin#dx12$acceptReservoir
    private static boolean acceptReservoir(int active, int cap, int rngState) {
        if (cap <= 0) {
            return false;
        }
        int free = cap - active;
        if (free <= 0) {
            return false;
        }
        int band = cap >>> 2;
        if (band <= 0 || free >= band) {
            return true;
        }
        float u = (rngState >>> 8) * (1.0f / (1 << 24));
        float ratio = (float) free / (float) band;
        return u < ratio * ratio;
    }

    // Mirrors SingleQuadParticleFastExtractMixin#dx12$updateCornerCache
    private static boolean updateCornerCache(
            float qx, float qy, float qz, float qw,
            int[] quatBits, float[] corners) {
        int bx = Float.floatToRawIntBits(qx);
        int by = Float.floatToRawIntBits(qy);
        int bz = Float.floatToRawIntBits(qz);
        int bw = Float.floatToRawIntBits(qw);
        if (quatBits[4] != 0
                && quatBits[0] == bx
                && quatBits[1] == by
                && quatBits[2] == bz
                && quatBits[3] == bw) {
            return true;
        }
        float qx2 = qx + qx;
        float qy2 = qy + qy;
        float qz2 = qz + qz;
        float qxx = qx * qx2;
        float qyy = qy * qy2;
        float qzz = qz * qz2;
        float qxy = qx * qy2;
        float qxz = qx * qz2;
        float qyz = qy * qz2;
        float qwx = qw * qx2;
        float qwy = qw * qy2;
        float qwz = qw * qz2;

        float rx = 1.0f - (qyy + qzz);
        float ry = qxy + qwz;
        float rz = qxz - qwy;

        float ux = qxy - qwz;
        float uy = 1.0f - (qxx + qzz);
        float uz = qyz + qwx;

        corners[0] = -rx - ux;
        corners[1] = -ry - uy;
        corners[2] = -rz - uz;
        corners[3] = -rx + ux;
        corners[4] = -ry + uy;
        corners[5] = -rz + uz;
        corners[6] = rx + ux;
        corners[7] = ry + uy;
        corners[8] = rz + uz;
        corners[9] = rx - ux;
        corners[10] = ry - uy;
        corners[11] = rz - uz;

        quatBits[0] = bx;
        quatBits[1] = by;
        quatBits[2] = bz;
        quatBits[3] = bw;
        quatBits[4] = 1;
        return false;
    }

    @Test
    void reservoirAlwaysAcceptsWhenFreeAtLeastQuarterCap() {
        int rng = 0x6D2B79F5;
        for (int cap : new int[] {SOFT_CAP, HARD_CAP}) {
            int band = cap >>> 2;
            int thresholdActive = cap - band;
            for (int active : new int[] {0, thresholdActive / 2, thresholdActive - 1, thresholdActive}) {
                assertTrue(acceptReservoir(active, cap, 0));
                assertTrue(acceptReservoir(active, cap, -1));
                rng = nextXorShift32(rng);
                assertTrue(acceptReservoir(active, cap, rng));
            }
        }
    }

    @Test
    void reservoirAlwaysRejectsAtOrAboveCap() {
        assertFalse(acceptReservoir(SOFT_CAP, SOFT_CAP, 0));
        assertFalse(acceptReservoir(SOFT_CAP + 1, SOFT_CAP, 0));
        assertFalse(acceptReservoir(HARD_CAP, HARD_CAP, 0));
        assertFalse(acceptReservoir(HARD_CAP + 500, HARD_CAP, 0));
        assertFalse(acceptReservoir(0, 0, 0));
        assertFalse(acceptReservoir(0, -10, 0));
    }

    @Test
    void reservoirFollowsQuadraticProbabilityCurveInsideBand() {
        int band = SOFT_CAP >>> 2; // 512
        int samples = 40_000;
        double[] fractions = {0.25, 0.50, 0.75};
        for (double frac : fractions) {
            int free = (int) Math.round(band * frac);
            int active = SOFT_CAP - free;
            int rng = 0x6D2B79F5;
            int accepted = 0;
            for (int i = 0; i < samples; i++) {
                rng = nextXorShift32(rng);
                if (acceptReservoir(active, SOFT_CAP, rng)) {
                    accepted++;
                }
            }
            double observed = (double) accepted / samples;
            double expected = frac * frac;
            assertEquals(expected, observed, 0.02,
                "Expected ~" + expected + " acceptance for free/band=" + frac + ", got " + observed);
        }
    }

    @Test
    void xorShiftNeverStallsAtZero() {
        int state = 0;
        for (int i = 0; i < 64; i++) {
            int next = nextXorShift32(state);
            assertNotEquals(0, next);
            state = next;
        }
    }

    @Test
    void cornerCacheHitMissAndRawBitComparison() {
        int[] quatBits = new int[5];
        float[] corners = new float[12];

        // First lookup is always a miss.
        assertFalse(updateCornerCache(0.0f, 0.0f, 0.0f, 1.0f, quatBits, corners));
        // Identity quaternion maps (±1, ±1, 0) to itself.
        assertCorner(corners, 0, -1.0f, -1.0f, 0.0f);
        assertCorner(corners, 1, -1.0f, 1.0f, 0.0f);
        assertCorner(corners, 2, 1.0f, 1.0f, 0.0f);
        assertCorner(corners, 3, 1.0f, -1.0f, 0.0f);

        // Identical raw bits hit cache.
        assertTrue(updateCornerCache(0.0f, 0.0f, 0.0f, 1.0f, quatBits, corners));

        // Raw bit comparison distinguishes -0.0f from +0.0f.
        assertFalse(updateCornerCache(-0.0f, 0.0f, 0.0f, 1.0f, quatBits, corners));
        assertTrue(updateCornerCache(-0.0f, 0.0f, 0.0f, 1.0f, quatBits, corners));

        // Changing any component misses and updates corners.
        float s = (float) Math.sin(Math.PI / 4.0);
        float c = (float) Math.cos(Math.PI / 4.0);
        assertFalse(updateCornerCache(0.0f, 0.0f, s, c, quatBits, corners));
        // +90° around Z rotates (x, y, 0) -> (-y, x, 0).
        assertCorner(corners, 0, 1.0f, -1.0f, 0.0f);
        assertCorner(corners, 1, -1.0f, -1.0f, 0.0f);
        assertCorner(corners, 2, -1.0f, 1.0f, 0.0f);
        assertCorner(corners, 3, 1.0f, 1.0f, 0.0f);
        assertTrue(updateCornerCache(0.0f, 0.0f, s, c, quatBits, corners));

        // 180° around Y flips X and Z.
        assertFalse(updateCornerCache(0.0f, 1.0f, 0.0f, 0.0f, quatBits, corners));
        assertCorner(corners, 0, 1.0f, -1.0f, 0.0f);
        assertCorner(corners, 1, 1.0f, 1.0f, 0.0f);
        assertCorner(corners, 2, -1.0f, 1.0f, 0.0f);
        assertCorner(corners, 3, -1.0f, -1.0f, 0.0f);
    }

    private static void assertCorner(float[] corners, int idx, float ex, float ey, float ez) {
        int base = idx * 3;
        assertEquals(ex, corners[base], EPS, "corner " + idx + " x");
        assertEquals(ey, corners[base + 1], EPS, "corner " + idx + " y");
        assertEquals(ez, corners[base + 2], EPS, "corner " + idx + " z");
    }
}
