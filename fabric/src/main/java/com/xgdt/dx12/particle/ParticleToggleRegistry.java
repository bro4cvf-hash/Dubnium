package com.xgdt.dx12.particle;

import com.xgdt.dx12.config.Dx12Config;
import it.unimi.dsi.fastutil.objects.Reference2BooleanOpenHashMap;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.ParticleTypes;

/**
 * Zero-allocation particle toggle registry keyed by {@link ParticleType} object identity
 * using {@link Reference2BooleanOpenHashMap}.
 * <p>
 * Mutations copy-on-write and swap a {@code volatile} map reference so reads on the
 * particle spawn hot path are lock-free and allocate nothing.
 */
public final class ParticleToggleRegistry {

    public static final Path DEFAULT_CONFIG_PATH = Path.of("config", "gl4dx12-particles.txt");

    private static volatile Reference2BooleanOpenHashMap<Object> enabledMap = createDefaultMap();
    private static volatile Object rainParticleType;
    private static volatile boolean mcTypesBound;

    private ParticleToggleRegistry() {}

    private static Reference2BooleanOpenHashMap<Object> createDefaultMap() {
        Reference2BooleanOpenHashMap<Object> map = new Reference2BooleanOpenHashMap<>();
        map.defaultReturnValue(true);
        return map;
    }

    private static void ensureMcTypesBound() {
        if (!mcTypesBound) {
            synchronized (ParticleToggleRegistry.class) {
                if (!mcTypesBound) {
                    rainParticleType = ParticleTypes.RAIN;
                    mcTypesBound = true;
                }
            }
        }
    }

    /**
     * Binds the rain-splash particle type object (exposed for pure-Java tests).
     */
    public static void setRainType(Object rainType) {
        rainParticleType = rainType;
    }

    public static void resetForTests() {
        enabledMap = createDefaultMap();
        rainParticleType = null;
        mcTypesBound = false;
    }

    /**
     * Hot-path check for Minecraft {@link ParticleType} spawns (zero allocation).
     */
    public static boolean isParticleAllowed(ParticleType<?> particleType) {
        if (particleType == null) {
            return false;
        }
        ensureMcTypesBound();
        return isTypeAllowed(particleType);
    }

    public static boolean isTypeAllowed(Object particleType) {
        if (particleType == null) {
            return false;
        }
        Dx12Config cfg = Dx12Config.getInstance();
        boolean master = cfg == null || cfg.isParticlesMaster();
        boolean rainSplash = cfg == null || cfg.isParticleRainSplash();
        return isTypeAllowed(particleType, master, rainSplash);
    }

    /**
     * Pure-Java testable identity-based lookup with no {@link Dx12Config} or Minecraft dependency.
     */
    public static boolean isTypeAllowed(Object particleType, boolean particlesMaster, boolean rainSplashEnabled) {
        if (particleType == null || !particlesMaster) {
            return false;
        }
        if (!rainSplashEnabled && particleType == rainParticleType) {
            return false;
        }
        return enabledMap.getBoolean(particleType);
    }

    public static void setTypeEnabled(Object particleType, boolean enabled) {
        if (particleType == null) {
            return;
        }
        synchronized (ParticleToggleRegistry.class) {
            Reference2BooleanOpenHashMap<Object> next = new Reference2BooleanOpenHashMap<>(enabledMap);
            next.defaultReturnValue(true);
            if (enabled) {
                next.removeBoolean(particleType);
            } else {
                next.put(particleType, false);
            }
            enabledMap = next;
        }
    }

    /**
     * Replaces the per-type disabled set by resolving each ID string via {@code resolver}.
     */
    public static int applyDisabledIds(Iterable<String> disabledIds, Function<String, Object> resolver) {
        if (resolver == null) {
            return 0;
        }
        Reference2BooleanOpenHashMap<Object> next = createDefaultMap();
        int applied = 0;
        if (disabledIds != null) {
            for (String id : disabledIds) {
                if (id == null || id.isBlank()) {
                    continue;
                }
                Object type = resolver.apply(id.trim());
                if (type != null) {
                    next.put(type, false);
                    applied++;
                }
            }
        }
        synchronized (ParticleToggleRegistry.class) {
            enabledMap = next;
        }
        return applied;
    }

    /**
     * Loads disabled particle IDs from {@code path}, ignoring blank lines and {@code #} comments.
     */
    public static List<String> loadDisabledIds(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return Collections.emptyList();
        }
        try {
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            List<String> ids = new ArrayList<>();
            for (String line : lines) {
                if (line == null) {
                    continue;
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                ids.add(trimmed);
            }
            return ids;
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }

    /**
     * Saves disabled particle IDs to {@code path}, creating parent directories as needed.
     */
    public static void saveDisabledIds(Path path, Iterable<String> disabledIds) throws IOException {
        if (path == null) {
            return;
        }
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        List<String> lines = new ArrayList<>();
        lines.add("# One disabled particle registry ID per line (e.g. minecraft:smoke)");
        if (disabledIds != null) {
            for (String id : disabledIds) {
                if (id != null && !id.isBlank()) {
                    lines.add(id.trim());
                }
            }
        }
        Files.write(path, lines, StandardCharsets.UTF_8);
    }
}
