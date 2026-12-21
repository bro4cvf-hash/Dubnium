package com.xgdt.dx12.world;

/**
 * Per-(x, z) column cache entry for biome precipitation lookups, matching vanilla's
 * {@code seaLevel + 17} snow-level rule (pure Java, zero MC dependency).
 *
 * <p>Below or at {@code seaLevel + 17}, precipitation is uniform for a given {@code (biome, seaLevel)}.
 * Above that threshold, temperature monotonically decreases with altitude, so warm (rain/none)
 * results hold up to {@code warmTop} and cold (snow) results hold from {@code coldBottom} upward.
 */
public final class PrecipitationColumn {
    public static final int UNKNOWN = -1;
    private static final int SNOW_LEVEL_OFFSET = 17;

    private Object biome;
    private int seaLevel;
    private int low = UNKNOWN;
    private int warm = UNKNOWN;
    private int warmTop = Integer.MIN_VALUE;
    private int cold = UNKNOWN;
    private int coldBottom = Integer.MAX_VALUE;

    /** Packs two signed 32-bit coordinates into one collision-free 64-bit key. */
    public static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    /** Converts a block coordinate to its biome quart coordinate (with vanilla -2 offset). */
    public static int quart(int block) {
        return (block - 2) >> 2;
    }

    /** Clamps a biome quart Y coordinate to a valid chunk section index. */
    public static int section(int quartY, int minQuartY, int sections) {
        if (sections <= 0) {
            return 0;
        }
        return Math.max(0, Math.min(quartY - minQuartY, sections * 4 - 1)) >> 2;
    }

    /**
     * Looks up a cached precipitation ordinal for {@code (biome, seaLevel, y)}.
     * Returns {@link #UNKNOWN} on miss or biome/seaLevel change.
     */
    public int get(Object biome, int seaLevel, int y) {
        if (this.biome != biome || this.seaLevel != seaLevel) {
            return UNKNOWN;
        }
        if (y <= seaLevel + SNOW_LEVEL_OFFSET) {
            return this.low;
        }
        if (y <= this.warmTop) {
            return this.warm;
        }
        return y >= this.coldBottom ? this.cold : UNKNOWN;
    }

    /** Stores a computed precipitation ordinal for {@code (biome, seaLevel, y)}. */
    public void put(Object biome, int seaLevel, int y, int value, boolean snow) {
        if (this.biome != biome || this.seaLevel != seaLevel) {
            this.biome = biome;
            this.seaLevel = seaLevel;
            this.low = this.warm = this.cold = UNKNOWN;
            this.warmTop = Integer.MIN_VALUE;
            this.coldBottom = Integer.MAX_VALUE;
        }
        if (y <= seaLevel + SNOW_LEVEL_OFFSET) {
            this.low = value;
        } else if (snow) {
            this.cold = value;
            this.coldBottom = Math.min(this.coldBottom, y);
        } else {
            this.warm = value;
            this.warmTop = Math.max(this.warmTop, y);
        }
    }
}
