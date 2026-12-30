package com.xgdt.dx12.dx12;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Maps Minecraft 26.3 RenderPearl pipeline location strings to Iris {@code gbuffers_*}
 * fallback chains with an O(1) per-pack-generation lookup cache.
 */
@Environment(EnvType.CLIENT)
public final class IrisGbufferProgramMap {
    public static final String[] CORE_PROGRAMS = {
        "gbuffers_terrain_solid",
        "gbuffers_terrain_cutout",
        "gbuffers_terrain",
        "gbuffers_water",
        "gbuffers_skybasic",
        "gbuffers_skytextured",
        "gbuffers_clouds",
        "gbuffers_entities_glowing",
        "gbuffers_armor_glint",
        "gbuffers_spidereyes",
        "gbuffers_entities",
        "gbuffers_block",
        "gbuffers_beaconbeam",
        "gbuffers_weather",
        "gbuffers_hand",
        "gbuffers_line",
        "gbuffers_textured_lit",
        "gbuffers_textured",
        "gbuffers_basic"
    };

    private static final String[] CHAIN_TERRAIN_SOLID = {
        "gbuffers_terrain_solid", "gbuffers_terrain", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_TERRAIN_CUTOUT = {
        "gbuffers_terrain_cutout", "gbuffers_terrain", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_WATER = {
        "gbuffers_water", "gbuffers_terrain", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_SKY_BASIC = {
        "gbuffers_skybasic", "gbuffers_basic"
    };
    private static final String[] CHAIN_SKY_TEXTURED = {
        "gbuffers_skytextured", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_CLOUDS = {
        "gbuffers_clouds", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_ENTITIES_GLOWING = {
        "gbuffers_entities_glowing", "gbuffers_entities", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_ARMOR_GLINT = {
        "gbuffers_armor_glint", "gbuffers_entities", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_SPIDER_EYES = {
        "gbuffers_spidereyes", "gbuffers_entities", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_ENTITIES = {
        "gbuffers_entities", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_BLOCK = {
        "gbuffers_block", "gbuffers_terrain", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_BEACON = {
        "gbuffers_beaconbeam", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_WEATHER = {
        "gbuffers_weather", "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_PARTICLE = {
        "gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic"
    };
    private static final String[] CHAIN_LINE = {
        "gbuffers_line", "gbuffers_basic"
    };
    private static final String[] CHAIN_HAND = {
        "gbuffers_hand", "gbuffers_entities", "gbuffers_textured_lit", "gbuffers_basic"
    };
    private static final String[] EMPTY = new String[0];
    private static final String MISS_SENTINEL = "";

    private static final Map<String, String> CACHE = new ConcurrentHashMap<>();
    private static volatile int cachedGeneration = -1;

    private IrisGbufferProgramMap() {
    }

    /** Clears the lookup cache when the active shader pack changes. */
    public static void clear() {
        CACHE.clear();
        cachedGeneration = -1;
    }

    /**
     * Resolves the first available Iris {@code gbuffers_*} program for the given
     * RenderPearl pipeline location, cached per {@code packGeneration}.
     * Returns {@code null} when the pipeline has no Iris world mapping or no candidate exists.
     */
    public static String resolve(String pipelineLocation, Predicate<String> available, int packGeneration) {
        if (pipelineLocation == null || pipelineLocation.isEmpty() || available == null) {
            return null;
        }
        if (cachedGeneration != packGeneration) {
            synchronized (IrisGbufferProgramMap.class) {
                if (cachedGeneration != packGeneration) {
                    CACHE.clear();
                    cachedGeneration = packGeneration;
                }
            }
        }
        String cached = CACHE.get(pipelineLocation);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        String[] chain = fallbackChain(pipelineLocation);
        String resolved = MISS_SENTINEL;
        for (int i = 0; i < chain.length; i++) {
            String candidate = chain[i];
            if (available.test(candidate)) {
                resolved = candidate;
                break;
            }
        }
        CACHE.putIfAbsent(pipelineLocation, resolved);
        return resolved.isEmpty() ? null : resolved;
    }

    /** Returns the ordered Iris fallback chain for a RenderPearl pipeline location. */
    public static String[] fallbackChain(String pipelineLocation) {
        if (pipelineLocation == null || pipelineLocation.isEmpty()) {
            return EMPTY;
        }
        String loc = pipelineLocation.toLowerCase(Locale.ROOT);
        if (loc.contains("solid_terrain") || loc.contains("terrain_solid")) {
            return CHAIN_TERRAIN_SOLID;
        }
        if (loc.contains("cutout_terrain") || loc.contains("cutout_mipped") || loc.contains("terrain_cutout")) {
            return CHAIN_TERRAIN_CUTOUT;
        }
        if (loc.contains("translucent_terrain") || loc.contains("tripwire") || loc.contains("water")) {
            return CHAIN_WATER;
        }
        if (loc.contains("sunrise_sunset") || loc.contains("end_sky") || loc.contains("stars") || loc.contains("/sky")) {
            return CHAIN_SKY_BASIC;
        }
        if (loc.contains("celestial") || loc.contains("/sun") || loc.contains("/moon")) {
            return CHAIN_SKY_TEXTURED;
        }
        if (loc.contains("cloud")) {
            return CHAIN_CLOUDS;
        }
        if (loc.contains("spidereyes") || loc.contains("eyes")) {
            return CHAIN_SPIDER_EYES;
        }
        if (loc.contains("armor_glint") || loc.contains("glint")) {
            return CHAIN_ARMOR_GLINT;
        }
        if (loc.contains("glowing") || loc.contains("outline")) {
            return CHAIN_ENTITIES_GLOWING;
        }
        if (loc.contains("beacon_beam")) {
            return CHAIN_BEACON;
        }
        if (loc.contains("block_entity") || loc.contains("chest") || loc.contains("sign") || loc.contains("banner")) {
            return CHAIN_BLOCK;
        }
        if (loc.contains("entity_") || loc.contains("armor_") || loc.contains("/entity")) {
            return CHAIN_ENTITIES;
        }
        if (loc.contains("weather") || loc.contains("rain") || loc.contains("snow")) {
            return CHAIN_WEATHER;
        }
        if (loc.contains("particle")) {
            return CHAIN_PARTICLE;
        }
        if (loc.contains("line_strip") || loc.contains("/lines") || loc.endsWith("line")) {
            return CHAIN_LINE;
        }
        if (loc.contains("/hand") || loc.contains("hand_")) {
            return CHAIN_HAND;
        }
        return EMPTY;
    }
}
