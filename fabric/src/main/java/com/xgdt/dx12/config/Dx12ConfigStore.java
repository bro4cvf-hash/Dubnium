package com.xgdt.dx12.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Backing {@link Properties} file I/O and typed parsing helpers for {@link Dx12Config}.
 */
final class Dx12ConfigStore {
    static final Logger LOGGER = LoggerFactory.getLogger("Dx12Config");
    private static final String FILE_NAME = "config/gl4dx12.properties";

    final Properties props = new Properties();
    private final Path configPath;

    Dx12ConfigStore() {
        this.configPath = Path.of(System.getProperty("user.dir"), FILE_NAME);
    }

    boolean exists() {
        return Files.exists(configPath);
    }

    void loadFromFile() throws Exception {
        try (var is = Files.newInputStream(configPath)) {
            props.load(is);
        }
    }

    void save() {
        try {
            Files.createDirectories(configPath.getParent());
            try (var os = Files.newOutputStream(configPath)) {
                props.store(os, "GL4DX12 Mod Configuration");
            }
        } catch (Exception e) {
            LOGGER.warn("[dx12-wm] Failed to save config: {}", e.getMessage());
        }
    }

    void setProp(String key, String value) {
        props.setProperty(key, value);
        save();
    }

    void setBool(String key, boolean value) {
        props.setProperty(key, String.valueOf(value));
        save();
    }

    void setInt(String key, int value) {
        props.setProperty(key, String.valueOf(value));
        save();
    }

    void putDefault(String key, String value) {
        props.setProperty(key, value);
    }

    void putDefault(String key, boolean value) {
        props.setProperty(key, String.valueOf(value));
    }

    void putDefault(String key, int value) {
        props.setProperty(key, String.valueOf(value));
    }

    String getString(String key, String def) {
        return props.getProperty(key, def).trim();
    }

    int getInt(String key, String defStr, int def) {
        return parseInt(props.getProperty(key, defStr), def);
    }

    int loadIntWithSysProp(String key, int def, int min, int max) {
        int val = clamp(parseInt(props.getProperty(key), def), min, max);
        return loadIntSysPropOverride(key, val, min, max);
    }

    static int loadIntSysPropOverride(String key, int fallback, int min, int max) {
        String raw = System.getProperty("dx12." + key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return clamp(parseInt(raw.trim(), fallback), min, max);
    }

    boolean loadBoolWithSysProp(String key, boolean def) {
        boolean val = parseBool(props.getProperty(key), def);
        return loadBoolSysPropOverride(key, val);
    }

    static boolean loadBoolSysPropOverride(String key, boolean fallback) {
        return parseBool(System.getProperty("dx12." + key), fallback);
    }

    static int parseInt(String val, int def) {
        try { return Integer.parseInt(val); } catch (NumberFormatException e) { return def; }
    }

    static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    static boolean parseBool(String val, boolean def) {
        if (val == null || val.isBlank()) {
            return def;
        }
        String s = val.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s)) {
            return true;
        }
        if ("false".equals(s) || "0".equals(s)) {
            return false;
        }
        return def;
    }

    Map<String, String> snapshotProperties() {
        Map<String, String> out = new TreeMap<>();
        synchronized (props) {
            for (String key : props.stringPropertyNames()) {
                out.put(key, props.getProperty(key));
            }
        }
        return out;
    }

    void setRaw(String key, String value) {
        synchronized (props) {
            if (value == null) {
                props.remove(key);
            } else {
                props.setProperty(key, value);
            }
        }
    }
}
