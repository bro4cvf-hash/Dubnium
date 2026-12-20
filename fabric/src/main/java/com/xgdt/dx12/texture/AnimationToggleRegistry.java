package com.xgdt.dx12.texture;

import com.xgdt.dx12.config.Dx12Config;
import java.util.Map;
import net.minecraft.resources.Identifier;

/**
 * Clean, zero-allocation animation toggle registry for block atlas sprites.
 * Replaces sequential {@code String.contains()} chains with an exact O(1) lookup map.
 */
public final class AnimationToggleRegistry {

    public enum AnimCategory {
        WATER_STILL,
        WATER_FLOW,
        LAVA_STILL,
        LAVA_FLOW,
        FIRE,
        PORTAL,
        SCULK,
        BLOCK_OTHER
    }

    private static final Map<String, AnimCategory> CATEGORY_BY_PATH = Map.ofEntries(
        Map.entry("block/water_still", AnimCategory.WATER_STILL),
        Map.entry("block/water_flow", AnimCategory.WATER_FLOW),
        Map.entry("block/lava_still", AnimCategory.LAVA_STILL),
        Map.entry("block/lava_flow", AnimCategory.LAVA_FLOW),
        Map.entry("block/fire_0", AnimCategory.FIRE),
        Map.entry("block/fire_1", AnimCategory.FIRE),
        Map.entry("block/soul_fire_0", AnimCategory.FIRE),
        Map.entry("block/soul_fire_1", AnimCategory.FIRE),
        Map.entry("block/campfire_fire", AnimCategory.FIRE),
        Map.entry("block/soul_campfire_fire", AnimCategory.FIRE),
        Map.entry("block/nether_portal", AnimCategory.PORTAL),
        Map.entry("block/sculk", AnimCategory.SCULK),
        Map.entry("block/sculk_vein", AnimCategory.SCULK),
        Map.entry("block/sculk_sensor_tendril_active", AnimCategory.SCULK),
        Map.entry("block/sculk_sensor_tendril_inactive", AnimCategory.SCULK),
        Map.entry("block/calibrated_sculk_sensor_amethyst", AnimCategory.SCULK),
        Map.entry("block/sculk_shrieker_inner_top", AnimCategory.SCULK),
        Map.entry("block/sculk_shrieker_can_summon_inner_top", AnimCategory.SCULK),
        Map.entry("block/sculk_catalyst_side_bloom", AnimCategory.SCULK),
        Map.entry("block/sculk_catalyst_top_bloom", AnimCategory.SCULK)
    );

    private AnimationToggleRegistry() {}

    /**
     * Exact O(1) classification by sprite path (e.g. {@code "block/water_still"}).
     */
    public static AnimCategory classify(String spritePath) {
        if (spritePath == null) {
            return AnimCategory.BLOCK_OTHER;
        }
        AnimCategory category = CATEGORY_BY_PATH.get(spritePath);
        return category != null ? category : AnimCategory.BLOCK_OTHER;
    }

    /**
     * Live reload-free check used by {@link com.xgdt.dx12.mixin.AnimationToggleMixin}
     * and Wave 8 GPU atlas gating ({@code TextureAtlasAnimGpuMixin.dx12$animFilter}).
     */
    public static boolean shouldTickSprite(Identifier id) {
        if (id == null) {
            return true;
        }
        return isAnimationAllowed(id.getPath());
    }

    public static boolean isAnimationAllowed(String spritePath) {
        return isAnimationAllowed(spritePath, Dx12Config.getInstance());
    }

    public static boolean isAnimationAllowed(String spritePath, Dx12Config cfg) {
        if (cfg == null) {
            return true;
        }
        return isCategoryAllowed(
            classify(spritePath),
            cfg.isAnimBlocksMaster(),
            cfg.isAnimWaterStill(),
            cfg.isAnimWaterFlow(),
            cfg.isAnimLavaStill(),
            cfg.isAnimLavaFlow(),
            cfg.isAnimFire(),
            cfg.isAnimPortal(),
            cfg.isAnimSculk()
        );
    }

    public static boolean isCategoryAllowed(AnimCategory category) {
        Dx12Config cfg = Dx12Config.getInstance();
        if (cfg == null) {
            return true;
        }
        return isCategoryAllowed(
            category,
            cfg.isAnimBlocksMaster(),
            cfg.isAnimWaterStill(),
            cfg.isAnimWaterFlow(),
            cfg.isAnimLavaStill(),
            cfg.isAnimLavaFlow(),
            cfg.isAnimFire(),
            cfg.isAnimPortal(),
            cfg.isAnimSculk()
        );
    }

    /**
     * Pure-Java testable predicate with no {@link Dx12Config} or Minecraft dependency.
     */
    public static boolean isAnimationAllowed(
        String spritePath,
        boolean blocksMaster,
        boolean waterStill,
        boolean waterFlow,
        boolean lavaStill,
        boolean lavaFlow,
        boolean fire,
        boolean portal,
        boolean sculk
    ) {
        return isCategoryAllowed(
            classify(spritePath),
            blocksMaster,
            waterStill,
            waterFlow,
            lavaStill,
            lavaFlow,
            fire,
            portal,
            sculk
        );
    }

    public static boolean isCategoryAllowed(
        AnimCategory category,
        boolean blocksMaster,
        boolean waterStill,
        boolean waterFlow,
        boolean lavaStill,
        boolean lavaFlow,
        boolean fire,
        boolean portal,
        boolean sculk
    ) {
        if (!blocksMaster) {
            return false;
        }
        if (category == null) {
            return true;
        }
        return switch (category) {
            case WATER_STILL -> waterStill;
            case WATER_FLOW -> waterFlow;
            case LAVA_STILL -> lavaStill;
            case LAVA_FLOW -> lavaFlow;
            case FIRE -> fire;
            case PORTAL -> portal;
            case SCULK -> sculk;
            case BLOCK_OTHER -> true;
        };
    }
}
