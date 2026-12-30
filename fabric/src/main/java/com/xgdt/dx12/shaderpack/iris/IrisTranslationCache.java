package com.xgdt.dx12.shaderpack.iris;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Disk cache for translated Iris shader packs under {@code dx12mod/iris_cache/<key>/}.
 * Reloading or restarting with an unchanged pack and options skips {@code shaderc}/{@code spvc}.
 */
public final class IrisTranslationCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");
    private static final String BRIDGE_VERSION = "iris-bridge-v21-sky-shimmer";
    private static final String MANIFEST_FILE = "manifest.json";
    private static final String INDEX_FILE = "index.json";
    private static final Path DEFAULT_ROOT = Path.of("dx12mod", "iris_cache");

    private IrisTranslationCache() {
    }

    public record CachedEntry(
        String manifestJson,
        Map<String, String> virtualFiles,
        Map<String, String> gbufferHlsl,
        List<String> skippedGeometryPasses,
        List<String> skippedShadowPasses,
        List<String> warnings,
        Integer shadowMapResolution,
        Float shadowDistance,
        Float sunPathRotation,
        Integer noiseTextureResolution
    ) {
    }

    public static String computeKey(Path packPath, Map<String, String> options) {
        long size = 0L;
        long mtime = 0L;
        String name = packPath == null ? "unknown" : packPath.getFileName().toString();
        if (packPath != null && Files.exists(packPath)) {
            try {
                BasicFileAttributes attrs = Files.readAttributes(packPath, BasicFileAttributes.class);
                size = attrs.size();
                mtime = attrs.lastModifiedTime().toMillis();
            } catch (IOException ignored) {
                // fall back to name-only
            }
        }
        StringBuilder payload = new StringBuilder(256);
        payload.append(BRIDGE_VERSION).append('|').append(name).append('|')
            .append(size).append('|').append(mtime);
        if (options != null && !options.isEmpty()) {
            TreeMap<String, String> sorted = new TreeMap<>(options);
            for (Map.Entry<String, String> e : sorted.entrySet()) {
                payload.append('|').append(e.getKey()).append('=').append(e.getValue());
            }
        }
        return sha256Hex(payload.toString());
    }

    public static CachedEntry load(Path packPath, Map<String, String> options) {
        return load(DEFAULT_ROOT, computeKey(packPath, options));
    }

    public static CachedEntry load(Path cacheRoot, String key) {
        Path dir = cacheRoot.resolve(key);
        Path indexPath = dir.resolve(INDEX_FILE);
        Path manifestPath = dir.resolve(MANIFEST_FILE);
        if (!Files.isRegularFile(indexPath) || !Files.isRegularFile(manifestPath)) {
            return null;
        }
        try {
            String manifestJson = Files.readString(manifestPath, StandardCharsets.UTF_8);
            JsonObject idx = JsonParser.parseString(
                Files.readString(indexPath, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!BRIDGE_VERSION.equals(idx.has("version") ? idx.get("version").getAsString() : "")) {
                return null;
            }
            Map<String, String> virtualFiles = readFileMap(dir, idx.getAsJsonObject("virtualFiles"));
            Map<String, String> gbufferHlsl = readFileMap(dir, idx.getAsJsonObject("gbufferHlsl"));
            List<String> skippedGeo = readStringList(idx.getAsJsonArray("skippedGeometryPasses"));
            List<String> skippedShadow = readStringList(idx.getAsJsonArray("skippedShadowPasses"));
            List<String> warnings = readStringList(idx.getAsJsonArray("warnings"));
            return new CachedEntry(manifestJson, virtualFiles, gbufferHlsl,
                skippedGeo, skippedShadow, warnings,
                readNullableInt(idx, "shadowMapResolution"),
                readNullableFloat(idx, "shadowDistance"),
                readNullableFloat(idx, "sunPathRotation"),
                readNullableInt(idx, "noiseTextureResolution"));
        } catch (Exception e) {
            LOGGER.warn("[shaderpack] Iris translation cache read failed for {}: {}", key, e.getMessage());
            return null;
        }
    }

    public static void store(Path packPath, Map<String, String> options, CachedEntry entry) {
        store(DEFAULT_ROOT, computeKey(packPath, options), entry);
    }

    public static void store(Path cacheRoot, String key, CachedEntry entry) {
        if (entry == null || entry.manifestJson() == null) {
            return;
        }
        Path dir = cacheRoot.resolve(key);
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(MANIFEST_FILE), entry.manifestJson(), StandardCharsets.UTF_8);
            JsonObject idx = new JsonObject();
            idx.addProperty("version", BRIDGE_VERSION);
            idx.add("virtualFiles", writeFileMap(dir, "vf_", entry.virtualFiles()));
            idx.add("gbufferHlsl", writeFileMap(dir, "gb_", entry.gbufferHlsl()));
            idx.add("skippedGeometryPasses", toJsonArray(entry.skippedGeometryPasses()));
            idx.add("skippedShadowPasses", toJsonArray(entry.skippedShadowPasses()));
            idx.add("warnings", toJsonArray(entry.warnings()));
            if (entry.shadowMapResolution() != null) {
                idx.addProperty("shadowMapResolution", entry.shadowMapResolution());
            }
            if (entry.shadowDistance() != null) {
                idx.addProperty("shadowDistance", entry.shadowDistance());
            }
            if (entry.sunPathRotation() != null) {
                idx.addProperty("sunPathRotation", entry.sunPathRotation());
            }
            if (entry.noiseTextureResolution() != null) {
                idx.addProperty("noiseTextureResolution", entry.noiseTextureResolution());
            }
            Files.writeString(dir.resolve(INDEX_FILE), idx.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.warn("[shaderpack] Iris translation cache write failed for {}: {}", key, e.getMessage());
        }
    }

    private static Map<String, String> readFileMap(Path dir, JsonObject mapObj) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (mapObj == null) {
            return out;
        }
        for (Map.Entry<String, JsonElement> e : mapObj.entrySet()) {
            Path file = dir.resolve(e.getValue().getAsString());
            if (!Files.isRegularFile(file)) {
                throw new IOException("Missing cached file: " + file.getFileName());
            }
            out.put(e.getKey(), Files.readString(file, StandardCharsets.UTF_8));
        }
        return Map.copyOf(out);
    }

    private static JsonObject writeFileMap(Path dir, String prefix, Map<String, String> map)
        throws IOException {
        JsonObject out = new JsonObject();
        if (map == null) {
            return out;
        }
        int i = 0;
        for (Map.Entry<String, String> e : map.entrySet()) {
            String safeName = prefix + i++ + "_" + sanitizeFilename(e.getKey()) + ".hlsl";
            Files.writeString(dir.resolve(safeName), e.getValue(), StandardCharsets.UTF_8);
            out.addProperty(e.getKey(), safeName);
        }
        return out;
    }

    private static List<String> readStringList(JsonArray arr) {
        if (arr == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>(arr.size());
        for (JsonElement e : arr) {
            out.add(e.getAsString());
        }
        return List.copyOf(out);
    }

    private static JsonArray toJsonArray(List<String> list) {
        JsonArray arr = new JsonArray();
        if (list != null) {
            for (String s : list) {
                arr.add(s);
            }
        }
        return arr;
    }

    private static Integer readNullableInt(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el != null && !el.isJsonNull()) ? el.getAsInt() : null;
    }

    private static Float readNullableFloat(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el != null && !el.isJsonNull()) ? el.getAsFloat() : null;
    }

    private static String sanitizeFilename(String virtualPath) {
        int slash = virtualPath.lastIndexOf('/');
        String base = slash >= 0 ? virtualPath.substring(slash + 1) : virtualPath;
        return base.replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
