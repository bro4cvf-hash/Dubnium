package com.xgdt.dx12.compat;

import com.xgdt.dx12.config.Dx12Config;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runtime guard that disables third-party mods superseded by DirectXmod's native implementations
 * ({@code moreculling} and {@code betterbiomeblend}) without crashing the game if a user leaves
 * them in their {@code mods/} folder.
 *
 * <p>Toggleable via {@code -Ddx12.disableSupersededMods=false} / {@code disableSupersededMods=false}.
 */
public final class SupersededModsGuard {

    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-compat");
    private static volatile boolean loggedMoreCulling;
    private static volatile boolean loggedBetterBiomeBlend;

    private SupersededModsGuard() {}

    /** Called during client initialization to detect and neutralize superseded mods. */
    public static void apply() {
        if (!Dx12Config.getInstance().isDisableSupersededMods()) {
            return;
        }
        if (ModCompatFlags.isMoreCullingLoaded()) {
            int disabled = disableMoreCullingConfig();
            if (!loggedMoreCulling) {
                loggedMoreCulling = true;
                LOGGER.warn(
                    "[compat] Detected 'moreculling' — disabled {} config flag(s) because DirectXmod provides native GPU/CPU culling.",
                    disabled
                );
            }
        }
        if (ModCompatFlags.isBetterBiomeBlendLoaded()) {
            if (!loggedBetterBiomeBlend) {
                loggedBetterBiomeBlend = true;
                LOGGER.warn(
                    "[compat] Detected 'betterbiomeblend' — superseded at priority 500 by DirectXmod's native separable OKLab BiomeBlendCache."
                );
            }
        }
    }

    /**
     * Reflectively turns off MoreCulling's runtime feature toggles on {@code MoreCulling.CONFIG}
     * (setting boolean culling/use/include flags to {@code false} and enum modes to {@code DEFAULT}
     * or {@code NONE} if available).
     *
     * @return number of config fields neutralized
     */
    public static int disableMoreCullingConfig() {
        try {
            Class<?> modClass = Class.forName("ca.fxco.moreculling.MoreCulling");
            Field configField = modClass.getField("CONFIG");
            Object config = configField.get(null);
            if (config == null) {
                return 0;
            }
            return disableMoreCullingConfigObject(config);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Exposed for unit tests without needing MoreCulling on the classpath. */
    public static int disableMoreCullingConfigObject(Object config) {
        if (config == null) {
            return 0;
        }
        int changed = 0;
        for (Field f : config.getClass().getFields()) {
            if (Modifier.isStatic(f.getModifiers()) || Modifier.isFinal(f.getModifiers())) {
                continue;
            }
            String name = f.getName();
            Class<?> type = f.getType();
            try {
                if (type == boolean.class) {
                    if (shouldDisableBooleanFlag(name) && f.getBoolean(config)) {
                        f.setBoolean(config, false);
                        changed++;
                    }
                } else if (type.isEnum() && name.toLowerCase().contains("culling")) {
                    Object neutral = findNeutralEnumConstant(type);
                    if (neutral != null && f.get(config) != neutral) {
                        f.set(config, neutral);
                        changed++;
                    }
                }
            } catch (Throwable ignored) {
                // Skip inaccessible/renamed fields gracefully across MoreCulling versions.
            }
        }
        return changed;
    }

    private static boolean shouldDisableBooleanFlag(String name) {
        String lower = name.toLowerCase();
        if (lower.startsWith("dont") || lower.contains("disable")) {
            return false;
        }
        return lower.contains("cull")
            || lower.startsWith("use")
            || lower.startsWith("include")
            || lower.startsWith("enable")
            || lower.contains("itemframe")
            || lower.contains("signtext")
            || lower.contains("beacon")
            || lower.contains("cloud")
            || lower.contains("rain")
            || lower.contains("powder")
            || lower.contains("gateway");
    }

    private static Object findNeutralEnumConstant(Class<?> enumType) {
        Object[] constants = enumType.getEnumConstants();
        if (constants == null) {
            return null;
        }
        for (Object c : constants) {
            String n = ((Enum<?>) c).name();
            if ("DEFAULT".equals(n) || "NONE".equals(n) || "OFF".equals(n) || "VANILLA".equals(n)) {
                return c;
            }
        }
        return null;
    }
}
