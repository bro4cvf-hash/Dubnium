package com.xgdt.dx12.world;

import java.util.function.IntUnaryOperator;
import net.minecraft.world.level.material.MapColor;

/**
 * 256-entry precomputed ARGB lookup table for {@link MapColor#getColorFromPackedId(int)}.
 *
 * <p>Ported from Polydium ({@code MapColorTable}). MC 26.2 {@code
 * MapTextureManager$MapInstance.updateTextureIfNeeded()} calls {@code getColorFromPackedId}
 * 16,384 times (128x128) per dirty map upload.
 *
 * <p>The {@link MapColor} lookup table lives in a lazy inner holder so pure-Java unit tests can
 * exercise {@link #buildTable(IntUnaryOperator)} and {@link #lookup(int[], int)} without
 * initializing {@code MapColor}.
 */
public final class MapColorTable {
    public static final int TABLE_SIZE = 256;

    private static final class Holder {
        static final int[] COLORS = buildTable(MapColor::getColorFromPackedId);
    }

    private MapColorTable() {
    }

    public static int get(int packedId) {
        return Holder.COLORS[packedId & 0xFF];
    }

    public static int[] buildTable(IntUnaryOperator resolver) {
        int[] colors = new int[TABLE_SIZE];
        for (int packedId = 0; packedId < TABLE_SIZE; packedId++) {
            colors[packedId] = resolver.applyAsInt(packedId);
        }
        return colors;
    }

    public static int lookup(int[] table, int packedId) {
        return table[packedId & 0xFF];
    }
}
