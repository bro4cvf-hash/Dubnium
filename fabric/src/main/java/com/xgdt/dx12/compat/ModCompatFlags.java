package com.xgdt.dx12.compat;

import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Lazy cached mod presence checks for DirectXmod third-party compatibility hooks (Wave 6A).
 *
 * <p>Falls back safely to {@code false} when Fabric Loader is unavailable (for example in
 * pure-Java unit tests).
 */
public final class ModCompatFlags {

    public static final String MOD_SCALABLE_LUX = "scalablelux";
    public static final String MOD_LAMB_DYN_LIGHTS = "lambdynlights";
    public static final String MOD_PARTICLE_CORE = "particle_core";
    public static final String MOD_XAERO_MINIMAP = "xaerominimap";
    public static final String MOD_XAERO_WORLD_MAP = "xaeroworldmap";
    public static final String MOD_SKIN_LAYERS_3D = "skinlayers3d";
    public static final String MOD_MORE_CULLING = "moreculling";
    public static final String MOD_BETTER_BIOME_BLEND = "betterbiomeblend";
    public static final String MOD_SODIUM = "sodium";
    public static final String MOD_SODIUM_EXTRA = "sodium-extra";
    public static final String MOD_ASYNC_PARTICLES = "asyncparticles";
    public static final String MOD_LITHIUM = "lithium";
    public static final String MOD_IXERIS = "ixeris";
    public static final String MOD_VISK = "visk";
    public static final String MOD_WALKSYLIB = "walksylib";
    public static final String MOD_OBE = "obe";
    public static final String MOD_C2ME_OPTS_WORLDGEN_VANILLA = "c2me-opts-worldgen-vanilla";
    public static final String MOD_RESOURCEFULLIB = "resourcefullib";
    public static final String MOD_PHYSICSMOD = "physicsmod";

    private static final ConcurrentHashMap<String, Boolean> CACHE = new ConcurrentHashMap<>();

    private ModCompatFlags() {
    }

    public static boolean isModLoaded(String modId) {
        if (modId == null || modId.isEmpty()) {
            return false;
        }
        return CACHE.computeIfAbsent(modId, ModCompatFlags::queryFabricLoader);
    }

    private static boolean queryFabricLoader(String modId) {
        try {
            return FabricLoader.getInstance().isModLoaded(modId);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isScalableLuxLoaded() {
        return isModLoaded(MOD_SCALABLE_LUX);
    }

    public static boolean isLambDynLightsLoaded() {
        return isModLoaded(MOD_LAMB_DYN_LIGHTS);
    }

    public static boolean isParticleCoreLoaded() {
        return isModLoaded(MOD_PARTICLE_CORE);
    }

    public static boolean isXaeroMinimapLoaded() {
        return isModLoaded(MOD_XAERO_MINIMAP);
    }

    public static boolean isXaeroWorldMapLoaded() {
        return isModLoaded(MOD_XAERO_WORLD_MAP);
    }

    public static boolean isXaeroLoaded() {
        return isXaeroMinimapLoaded() || isXaeroWorldMapLoaded();
    }

    public static boolean isSkinLayers3dLoaded() {
        return isModLoaded(MOD_SKIN_LAYERS_3D);
    }

    public static boolean isMoreCullingLoaded() {
        return isModLoaded(MOD_MORE_CULLING);
    }

    public static boolean isBetterBiomeBlendLoaded() {
        return isModLoaded(MOD_BETTER_BIOME_BLEND);
    }

    public static boolean isSodiumLoaded() {
        return isModLoaded(MOD_SODIUM);
    }

    public static boolean isSodiumExtraLoaded() {
        return isModLoaded(MOD_SODIUM_EXTRA);
    }

    public static boolean isAsyncParticlesLoaded() {
        return isModLoaded(MOD_ASYNC_PARTICLES);
    }

    public static boolean isLithiumLoaded() {
        return isModLoaded(MOD_LITHIUM);
    }

    public static boolean isIxerisLoaded() {
        return isModLoaded(MOD_IXERIS);
    }

    public static boolean isViskLoaded() {
        return isModLoaded(MOD_VISK);
    }

    public static boolean isWalksyLibLoaded() {
        return isModLoaded(MOD_WALKSYLIB);
    }

    public static boolean isObeLoaded() {
        return isModLoaded(MOD_OBE);
    }

    public static boolean isC2meOptsWorldgenVanillaLoaded() {
        return isModLoaded(MOD_C2ME_OPTS_WORLDGEN_VANILLA);
    }

    public static boolean isResourcefulLibLoaded() {
        return isModLoaded(MOD_RESOURCEFULLIB);
    }

    public static boolean isPhysicsModLoaded() {
        return isModLoaded(MOD_PHYSICSMOD);
    }

    public static void resetForTest() {
        CACHE.clear();
    }
}
