package com.xgdt.dx12.terrain;

/**
 * Pure division-free modular wrapping helper for {@code RotatingSectionStorage}.
 *
 * <p>For a rotating XZ ring of width {@code size = 2 * radius + 1} starting at
 * {@code minCoord = center - radius}, any in-bounds coordinate satisfies
 * {@code d = coord - minCoord ∈ [0, size - 1]}. Given precomputed
 * {@code minCoordMod = Math.floorMod(minCoord, size) ∈ [0, size - 1]},
 * {@code d + minCoordMod ∈ [0, 2 * size - 2]}, so a single conditional subtract
 * matches {@link Math#floorMod(int, int)} bit-for-bit with zero {@code idiv}.
 */
public final class SectionModuloMath {

    private SectionModuloMath() {}

    /**
     * Computes {@code Math.floorMod(coord, size)} without integer division when
     * {@code coord ∈ [minCoord, minCoord + size - 1]}.
     *
     * @param coord       section coordinate on X or Z
     * @param minCoord    inclusive ring minimum ({@code center - radius})
     * @param minCoordMod precomputed {@code Math.floorMod(minCoord, size)}
     * @param size        ring width ({@code 2 * radius + 1}, must be {@code > 0})
     * @return wrapped ring index in {@code [0, size - 1]}
     */
    public static int wrapInRange(int coord, int minCoord, int minCoordMod, int size) {
        int d = coord - minCoord;
        if (d >= 0 && d < size) {
            int wrapped = d + minCoordMod;
            return wrapped >= size ? wrapped - size : wrapped;
        }
        return Math.floorMod(coord, size);
    }
}
