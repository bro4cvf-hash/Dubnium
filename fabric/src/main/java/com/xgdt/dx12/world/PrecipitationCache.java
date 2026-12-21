package com.xgdt.dx12.world;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.function.Supplier;

/**
 * Bounded precipitation and uniform-biome section cache keyed on {@code (x, z)} columns
 * and {@code (chunkX, chunkZ)} chunks (pure Java, zero MC dependency so it is fully unit-testable).
 *
 * <p>Avoids repeated 4-corner quart biome blending and Perlin temperature noise evaluations
 * inside MC 26.2 {@code WeatherEffectRenderer#extractRenderState} (441 calls/frame at radius 10)
 * and {@code ClientLevel#getPrecipitationAt}.
 */
public final class PrecipitationCache<B> {
    public static final int DEFAULT_LIMIT = 16384;

    private final int limit;
    private final Long2ObjectOpenHashMap<Object[]> sections = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<PrecipitationColumn> columns = new Long2ObjectOpenHashMap<>();
    private Object activeLevel;
    private long lastChunkKey;
    private Object[] lastSections;
    private int generation;

    public PrecipitationCache() {
        this(DEFAULT_LIMIT);
    }

    public PrecipitationCache(int limit) {
        this.limit = Math.max(1, limit);
    }

    /** Clears all cached state if {@code level} differs from the previously active level. */
    public void ensureLevel(Object level) {
        if (this.activeLevel != level) {
            clear();
            this.activeLevel = level;
        }
    }

    /** Invalidates the cached uniform-biome section array for a single chunk. */
    public void invalidateChunk(int chunkX, int chunkZ) {
        long key = PrecipitationColumn.key(chunkX, chunkZ);
        if (this.lastSections != null && this.lastChunkKey == key) {
            this.lastSections = null;
        }
        this.sections.remove(key);
    }

    /** Looks up or populates the uniform-biome section array for {@code (chunkX, chunkZ)}. */
    public Object[] getOrComputeSections(int chunkX, int chunkZ, Supplier<Object[]> loader) {
        long key = PrecipitationColumn.key(chunkX, chunkZ);
        if (this.lastSections != null && this.lastChunkKey == key) {
            return this.lastSections;
        }
        Object[] result = this.sections.get(key);
        if (result == null) {
            result = loader.get();
            if (result == null) {
                return null;
            }
            if (this.sections.size() >= this.limit) {
                this.sections.clear();
            }
            this.sections.put(key, result);
        }
        this.lastChunkKey = key;
        this.lastSections = result;
        return result;
    }

    /**
     * Looks up a cached precipitation ordinal for {@code (biome, seaLevel, x, y, z)}.
     * Returns {@link PrecipitationColumn#UNKNOWN} on miss.
     */
    public int getPrecipitationOrdinal(B biome, int seaLevel, int x, int y, int z) {
        PrecipitationColumn col = this.columns.get(PrecipitationColumn.key(x, z));
        return col == null ? PrecipitationColumn.UNKNOWN : col.get(biome, seaLevel, y);
    }

    /** Stores a computed precipitation ordinal for {@code (biome, seaLevel, x, y, z)}. */
    public void putPrecipitationOrdinal(B biome, int seaLevel, int x, int y, int z, int ordinal, boolean snow) {
        long key = PrecipitationColumn.key(x, z);
        PrecipitationColumn col = this.columns.get(key);
        if (col == null) {
            if (this.columns.size() >= this.limit) {
                this.columns.clear();
            }
            col = new PrecipitationColumn();
            this.columns.put(key, col);
        }
        col.put(biome, seaLevel, y, ordinal, snow);
    }

    public int generation() {
        return this.generation;
    }

    public int sectionCount() {
        return this.sections.size();
    }

    public int columnCount() {
        return this.columns.size();
    }

    public void clear() {
        this.sections.clear();
        this.columns.clear();
        this.lastSections = null;
        this.generation++;
    }
}
