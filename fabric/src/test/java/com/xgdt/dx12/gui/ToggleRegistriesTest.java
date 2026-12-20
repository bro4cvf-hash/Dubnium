package com.xgdt.dx12.gui;

import com.xgdt.dx12.particle.ParticleToggleRegistry;
import com.xgdt.dx12.texture.AnimationToggleRegistry;
import com.xgdt.dx12.texture.AnimationToggleRegistry.AnimCategory;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToggleRegistriesTest {

    @AfterEach
    void resetParticleRegistry() {
        ParticleToggleRegistry.resetForTests();
    }

    @Test
    void animationExactClassification() {
        assertEquals(AnimCategory.WATER_STILL, AnimationToggleRegistry.classify("block/water_still"));
        assertEquals(AnimCategory.WATER_FLOW, AnimationToggleRegistry.classify("block/water_flow"));
        assertEquals(AnimCategory.LAVA_STILL, AnimationToggleRegistry.classify("block/lava_still"));
        assertEquals(AnimCategory.LAVA_FLOW, AnimationToggleRegistry.classify("block/lava_flow"));
        assertEquals(AnimCategory.FIRE, AnimationToggleRegistry.classify("block/fire_0"));
        assertEquals(AnimCategory.FIRE, AnimationToggleRegistry.classify("block/soul_fire_1"));
        assertEquals(AnimCategory.FIRE, AnimationToggleRegistry.classify("block/campfire_fire"));
        assertEquals(AnimCategory.PORTAL, AnimationToggleRegistry.classify("block/nether_portal"));
        assertEquals(AnimCategory.SCULK, AnimationToggleRegistry.classify("block/sculk"));
        assertEquals(AnimCategory.SCULK, AnimationToggleRegistry.classify("block/sculk_sensor_tendril_active"));

        // Exact match only (non-exact variants stay BLOCK_OTHER)
        assertEquals(AnimCategory.BLOCK_OTHER, AnimationToggleRegistry.classify("block/water_still_custom"));
        assertEquals(AnimCategory.BLOCK_OTHER, AnimationToggleRegistry.classify("block/prismarine"));
        assertEquals(AnimCategory.BLOCK_OTHER, AnimationToggleRegistry.classify(null));
    }

    @Test
    void animationMasterAndPerCategoryFlags() {
        // Master switch off disables everything, including BLOCK_OTHER
        assertFalse(AnimationToggleRegistry.isAnimationAllowed(
            "block/water_still", false, true, true, true, true, true, true, true));
        assertFalse(AnimationToggleRegistry.isAnimationAllowed(
            "block/prismarine", false, true, true, true, true, true, true, true));

        // Individual toggles isolate categories cleanly
        assertFalse(AnimationToggleRegistry.isAnimationAllowed(
            "block/water_still", true, false, true, true, true, true, true, true));
        assertTrue(AnimationToggleRegistry.isAnimationAllowed(
            "block/water_flow", true, false, true, true, true, true, true, true));
        assertFalse(AnimationToggleRegistry.isAnimationAllowed(
            "block/lava_flow", true, true, true, true, false, true, true, true));
        assertTrue(AnimationToggleRegistry.isAnimationAllowed(
            "block/lava_still", true, true, true, true, false, true, true, true));
        assertFalse(AnimationToggleRegistry.isAnimationAllowed(
            "block/fire_0", true, true, true, true, true, false, true, true));
        assertFalse(AnimationToggleRegistry.isAnimationAllowed(
            "block/nether_portal", true, true, true, true, true, true, false, true));
        assertFalse(AnimationToggleRegistry.isAnimationAllowed(
            "block/sculk_vein", true, true, true, true, true, true, true, false));
        assertTrue(AnimationToggleRegistry.isAnimationAllowed(
            "block/prismarine", true, false, false, false, false, false, false, false));
    }

    @Test
    void particleRegistryUsesIdentityLookupAndDefaultsTrue() {
        String keyA = new String("minecraft:flame");
        String keyB = new String("minecraft:flame");

        assertTrue(ParticleToggleRegistry.isTypeAllowed(keyA, true, true));
        assertTrue(ParticleToggleRegistry.isTypeAllowed(keyB, true, true));

        ParticleToggleRegistry.setTypeEnabled(keyA, false);
        assertFalse(ParticleToggleRegistry.isTypeAllowed(keyA, true, true));
        // Distinct instance with equal string content stays enabled (reference equality)
        assertTrue(ParticleToggleRegistry.isTypeAllowed(keyB, true, true));

        ParticleToggleRegistry.setTypeEnabled(keyA, true);
        assertTrue(ParticleToggleRegistry.isTypeAllowed(keyA, true, true));
    }

    @Test
    void particleMasterRainAndNullSafety() {
        Object rain = new Object();
        Object smoke = new Object();
        ParticleToggleRegistry.setRainType(rain);

        assertFalse(ParticleToggleRegistry.isTypeAllowed(null, true, true));
        assertFalse(ParticleToggleRegistry.isTypeAllowed(smoke, false, true));
        assertFalse(ParticleToggleRegistry.isTypeAllowed(rain, true, false));
        assertTrue(ParticleToggleRegistry.isTypeAllowed(smoke, true, false));
        assertTrue(ParticleToggleRegistry.isTypeAllowed(rain, true, true));
    }

    @Test
    void particlePersistenceRoundTrip(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve("gl4dx12-particles.txt");
        ParticleToggleRegistry.saveDisabledIds(file, List.of("minecraft:smoke", "  ", "minecraft:flame"));

        List<String> loaded = ParticleToggleRegistry.loadDisabledIds(file);
        assertEquals(List.of("minecraft:smoke", "minecraft:flame"), loaded);

        Object smoke = new Object();
        Object flame = new Object();
        Object spark = new Object();
        Map<String, Object> resolver = Map.of(
            "minecraft:smoke", smoke,
            "minecraft:flame", flame
        );
        int applied = ParticleToggleRegistry.applyDisabledIds(loaded, resolver::get);
        assertEquals(2, applied);
        assertFalse(ParticleToggleRegistry.isTypeAllowed(smoke, true, true));
        assertFalse(ParticleToggleRegistry.isTypeAllowed(flame, true, true));
        assertTrue(ParticleToggleRegistry.isTypeAllowed(spark, true, true));
    }
}
