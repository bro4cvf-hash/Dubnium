package com.xgdt.dx12.dx12;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;

/** Helpers for MC 26.3 biome precipitation, BIOME_* constants, and custom uniform slot logging. */
@Environment(EnvType.CLIENT)
final class IrisBiomeUniforms {
    private static final int LOG_SLOT_MASK =
        (1 << 0) | (1 << 1) | (1 << 3) | (1 << 4)
            | (1 << 5) | (1 << 7) | (1 << 11) | (1 << 19);

    private IrisBiomeUniforms() {}

    /**
     * Maps the biome's intrinsic precipitation at {@code pos} (independent of current rain state)
     * to the Iris {@code biome_precipitation} integer code: NONE=0, RAIN=1, SNOW=2.
     */
    static int precipitationCode(Level level, BlockPos pos) {
        if (level == null || pos == null) return 0;
        Holder<Biome> holder = level.getBiome(pos);
        if (holder == null || !holder.isBound()) return 0;
        Biome.Precipitation p = holder.value().getPrecipitationAt(pos, level.getSeaLevel());
        if (p == null) return 0;
        return switch (p) {
            case RAIN -> 1;
            case SNOW -> 2;
            default -> 0;
        };
    }

    /**
     * Returns the sentinel value for {@code BIOME_*} constants.
     * Never return {@code Float.NaN}: {@code IrisExpressionEvaluator.parseVarRef} clamps NaN to 0f.
     */
    static float lookupBiomeConst(String name) {
        return name != null && name.startsWith("BIOME_") ? -1.0f : 0.0f;
    }

    /** Formats selected custom uniform slots {0, 1, 3, 4, 5, 7, 11, 19} in slot order. */
    static String formatLogSlots(Map<String, Integer> slots, Map<String, float[]> evalVars) {
        if (slots == null || slots.isEmpty() || evalVars == null || evalVars.isEmpty()) return "";
        TreeMap<Integer, String> ordered = new TreeMap<>();
        for (Map.Entry<String, Integer> e : slots.entrySet()) {
            Integer idx = e.getValue();
            if (idx == null || idx < 0 || idx >= 32 || (LOG_SLOT_MASK & (1 << idx)) == 0) continue;
            float[] v = evalVars.get(e.getKey());
            if (v != null) ordered.putIfAbsent(idx, "s" + idx + "(" + e.getKey() + ")=" + fmtVal(v));
        }
        if (ordered.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String entry : ordered.values()) {
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(entry);
        }
        return " slots=[" + sb + "]";
    }

    static String f3(float v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }

    static String fmtVal(float[] v) {
        return (v[1] != 0.0f || v[2] != 0.0f || v[3] != 0.0f)
            ? "(" + f3(v[0]) + "," + f3(v[1]) + "," + f3(v[2]) + (v[3] != 0.0f ? "," + f3(v[3]) : "") + ")"
            : f3(v[0]);
    }
}
