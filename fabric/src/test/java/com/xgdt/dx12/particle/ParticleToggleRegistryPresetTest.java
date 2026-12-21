package com.xgdt.dx12.particle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ParticleToggleRegistryPresetTest {

    @AfterEach
    void tearDown() {
        ParticleToggleRegistry.resetForTests();
    }

    @Test
    void categoryPresetsToggleOnlyResolvedIdsAndPreserveOtherTypes() {
        Map<String, Object> types = new HashMap<>();
        Object smoke = new Object();
        Object largeSmoke = new Object();
        Object heart = new Object();
        types.put("minecraft:smoke", smoke);
        types.put("minecraft:large_smoke", largeSmoke);
        types.put("minecraft:heart", heart);

        int disabled = ParticleToggleRegistry.applyCategoryPreset(
            ParticleToggleRegistry.PresetCategory.SMOKE,
            false,
            types::get
        );
        assertEquals(2, disabled);
        assertFalse(ParticleToggleRegistry.isTypeAllowed(smoke, true, true));
        assertFalse(ParticleToggleRegistry.isTypeAllowed(largeSmoke, true, true));
        assertTrue(ParticleToggleRegistry.isTypeAllowed(heart, true, true));

        int reenabled = ParticleToggleRegistry.applyCategoryPreset(
            ParticleToggleRegistry.PresetCategory.SMOKE,
            true,
            types::get
        );
        assertEquals(2, reenabled);
        assertTrue(ParticleToggleRegistry.isTypeAllowed(smoke, true, true));
        assertTrue(ParticleToggleRegistry.isTypeAllowed(largeSmoke, true, true));
    }

    @Test
    void categoryIdsAreNonEmptyAndHandleNullsSafely() {
        for (ParticleToggleRegistry.PresetCategory cat : ParticleToggleRegistry.PresetCategory.values()) {
            assertFalse(ParticleToggleRegistry.getCategoryIds(cat).isEmpty());
        }
        assertTrue(ParticleToggleRegistry.getCategoryIds(null).isEmpty());
        assertEquals(0, ParticleToggleRegistry.applyCategoryPreset(null, false, s -> null));
        assertEquals(0, ParticleToggleRegistry.applyCategoryPreset(ParticleToggleRegistry.PresetCategory.RAIN, false, null));
    }
}
