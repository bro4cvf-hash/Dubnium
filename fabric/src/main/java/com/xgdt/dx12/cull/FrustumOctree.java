package com.xgdt.dx12.cull;

/**
 * Two-level frustum culling octree for a {@code 128 x 128 x 128} chunk area:
 * {@code 128^3 -> 8 x 64^3 -> 64 x 32^3} leaves packed into a single 64-bit mask.
 *
 * <p>Uses a pluggable {@link AabbTester} so callers can bind JOML's {@code FrustumIntersection}
 * (via {@link #fromJoml(int)}) or pure-Java test doubles with zero allocation.
 */
public final class FrustumOctree {

    public static final int AREA_SIZE = 128;
    public static final int OCTANT_SIZE = 64;
    public static final int LEAF_SIZE = 32;
    public static final int LEAF_COUNT = 64;

    public static final int OUTSIDE = 0;
    public static final int INTERSECT = 1;
    public static final int INSIDE = 2;

    /** Precomputed 8-bit leaf masks for each of the eight 64^3 octants. */
    private static final long[] OCTANT_LEAF_MASKS = new long[8];

    static {
        for (int o1 = 0; o1 < 8; o1++) {
            int ox = o1 & 1;
            int oy = (o1 >> 1) & 1;
            int oz = (o1 >> 2) & 1;
            long mask = 0L;
            for (int o2 = 0; o2 < 8; o2++) {
                int gx = (ox << 1) | (o2 & 1);
                int gy = (oy << 1) | ((o2 >> 1) & 1);
                int gz = (oz << 1) | ((o2 >> 2) & 1);
                mask |= 1L << leafIndex(gx, gy, gz);
            }
            OCTANT_LEAF_MASKS[o1] = mask;
        }
    }

    private FrustumOctree() {
    }

    /**
     * Functional interface for testing an axis-aligned bounding box against a frustum.
     * Must return {@link #OUTSIDE}, {@link #INTERSECT}, or {@link #INSIDE}.
     */
    @FunctionalInterface
    public interface AabbTester {
        int testAab(float minX, float minY, float minZ, float maxX, float maxY, float maxZ);
    }

    /**
     * Converts a JOML {@code FrustumIntersection.intersectAab(...)} return code to
     * {@link #INSIDE}, {@link #INTERSECT}, or {@link #OUTSIDE}.
     * In JOML: {@code -2 == INSIDE}, {@code -1 == INTERSECT}, {@code >= 0 == OUTSIDE (plane index)}.
     */
    public static int fromJoml(int jomlResult) {
        if (jomlResult == -2) {
            return INSIDE;
        }
        if (jomlResult == -1) {
            return INTERSECT;
        }
        return OUTSIDE;
    }

    /**
     * Computes the 64-bit visibility mask for all {@code 32^3} leaves inside the
     * {@code 128^3} volume starting at {@code (minX, minY, minZ)}.
     *
     * <p>Bit {@code leafIndex(gx, gy, gz)} is {@code 1} if that leaf is visible
     * ({@link #INSIDE} or {@link #INTERSECT}), or {@code 0} if {@link #OUTSIDE}.
     */
    public static long test(float minX, float minY, float minZ, AabbTester tester) {
        int rootResult = tester.testAab(
                minX, minY, minZ,
                minX + AREA_SIZE, minY + AREA_SIZE, minZ + AREA_SIZE);
        if (rootResult == OUTSIDE) {
            return 0L;
        }
        if (rootResult == INSIDE) {
            return ~0L;
        }

        long visibleLeaves = 0L;
        for (int o1 = 0; o1 < 8; o1++) {
            int ox = o1 & 1;
            int oy = (o1 >> 1) & 1;
            int oz = (o1 >> 2) & 1;
            float oMinX = minX + (ox << 6);
            float oMinY = minY + (oy << 6);
            float oMinZ = minZ + (oz << 6);

            int octResult = tester.testAab(
                    oMinX, oMinY, oMinZ,
                    oMinX + OCTANT_SIZE, oMinY + OCTANT_SIZE, oMinZ + OCTANT_SIZE);
            if (octResult == OUTSIDE) {
                continue;
            }
            if (octResult == INSIDE) {
                visibleLeaves |= OCTANT_LEAF_MASKS[o1];
                continue;
            }

            for (int o2 = 0; o2 < 8; o2++) {
                int sx = o2 & 1;
                int sy = (o2 >> 1) & 1;
                int sz = (o2 >> 2) & 1;
                float lMinX = oMinX + (sx << 5);
                float lMinY = oMinY + (sy << 5);
                float lMinZ = oMinZ + (sz << 5);

                int leafResult = tester.testAab(
                        lMinX, lMinY, lMinZ,
                        lMinX + LEAF_SIZE, lMinY + LEAF_SIZE, lMinZ + LEAF_SIZE);
                if (leafResult != OUTSIDE) {
                    int gx = (ox << 1) | sx;
                    int gy = (oy << 1) | sy;
                    int gz = (oz << 1) | sz;
                    visibleLeaves |= 1L << leafIndex(gx, gy, gz);
                }
            }
        }
        return visibleLeaves;
    }

    /** Returns the linear leaf index in {@code [0, 63]} for leaf grid coords {@code gx, gy, gz in [0, 3]}. */
    public static int leafIndex(int gx, int gy, int gz) {
        return (gz << 4) | (gy << 2) | gx;
    }

    /** Converts area-local block/position offsets {@code [0, 127]} to a leaf index in {@code [0, 63]}. */
    public static int leafIndexFromOffset(int localX, int localY, int localZ) {
        int gx = (localX >> 5) & 3;
        int gy = (localY >> 5) & 3;
        int gz = (localZ >> 5) & 3;
        return leafIndex(gx, gy, gz);
    }

    /** Returns {@code true} if the specified leaf index {@code [0, 63]} is set in {@code mask}. */
    public static boolean isLeafVisible(long mask, int leafIndex) {
        return (mask & (1L << leafIndex)) != 0L;
    }

    /** Returns {@code true} if the leaf at grid coords {@code (gx, gy, gz)} is set in {@code mask}. */
    public static boolean isLeafVisible(long mask, int gx, int gy, int gz) {
        return (mask & (1L << leafIndex(gx, gy, gz))) != 0L;
    }
}
