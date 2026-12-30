package com.xgdt.dx12.shaderpack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * {@link ShaderPackManifest} 的 JSON 解析辅助类。
 */
@Environment(EnvType.CLIENT)
final class ShaderPackManifestParser {
    private ShaderPackManifestParser() {
    }

    static int indexOf(String target) {
        if (target == null || !target.startsWith("fx:")) {
            return -1;
        }
        try {
            return Integer.parseInt(target.substring(3).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static ShaderPackManifest parse(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        int version = root.has("version") ? root.get("version").getAsInt()
            : ShaderPackManifest.SUPPORTED_VERSION;
        if (version > ShaderPackManifest.SUPPORTED_VERSION) {
            throw new IllegalArgumentException("Unsupported pipeline.json version " + version
                + " (max " + ShaderPackManifest.SUPPORTED_VERSION + ")");
        }
        List<ShaderPackManifest.Pass> passes = new ArrayList<>();
        JsonArray array = root.getAsJsonArray("passes");
        if (array == null) {
            throw new IllegalArgumentException("pipeline.json is missing the \"passes\" array");
        }
        for (JsonElement element : array) {
            passes.add(parsePass(element.getAsJsonObject()));
        }
        List<ShaderPackManifest.TextureDecl> textures = new ArrayList<>();
        if (root.has("textures")) {
            for (JsonElement element : root.getAsJsonArray("textures")) {
                textures.add(parseTextureDecl(element.getAsJsonObject()));
            }
        }
        boolean replacesVanillaSky = root.has("replaceVanillaSky")
            && root.get("replaceVanillaSky").getAsBoolean();
        Map<Integer, ShaderPackManifest.BufferSpec> fxBuffers = parseFxBuffers(root);
        return ShaderPackManifest.of(version, List.copyOf(passes), List.copyOf(textures),
            replacesVanillaSky, Map.copyOf(fxBuffers));
    }

    private static Map<Integer, ShaderPackManifest.BufferSpec> parseFxBuffers(JsonObject root) {
        Map<Integer, ShaderPackManifest.BufferSpec> out = new LinkedHashMap<>();
        if (!root.has("fxBuffers") || !root.get("fxBuffers").isJsonObject()) {
            return out;
        }
        JsonObject obj = root.getAsJsonObject("fxBuffers");
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            int idx = parseBufferKey(entry.getKey());
            if (idx < 0 || !entry.getValue().isJsonObject()) {
                continue;
            }
            JsonObject b = entry.getValue().getAsJsonObject();
            String fmt = b.has("format") ? b.get("format").getAsString() : "RGBA16F";
            float scale = b.has("scale") ? b.get("scale").getAsFloat() : 1.0f;
            float scaleX = b.has("scaleX") ? b.get("scaleX").getAsFloat() : scale;
            float scaleY = b.has("scaleY") ? b.get("scaleY").getAsFloat() : scale;
            boolean clear = b.has("clear") && b.get("clear").getAsBoolean();
            float[] clearColor = new float[]{0.0f, 0.0f, 0.0f, 0.0f};
            if (b.has("clearColor") && b.get("clearColor").isJsonArray()) {
                JsonArray cc = b.getAsJsonArray("clearColor");
                for (int i = 0; i < 4 && i < cc.size(); i++) {
                    clearColor[i] = cc.get(i).getAsFloat();
                }
            }
            int fixedWidth = b.has("fixedWidth") ? b.get("fixedWidth").getAsInt()
                : (b.has("width") ? b.get("width").getAsInt() : 0);
            int fixedHeight = b.has("fixedHeight") ? b.get("fixedHeight").getAsInt()
                : (b.has("height") ? b.get("height").getAsInt() : 0);
            out.put(idx, new ShaderPackManifest.BufferSpec(fmt, scaleX, scaleY, clear, clearColor,
                fixedWidth, fixedHeight));
        }
        return out;
    }

    private static int parseBufferKey(String key) {
        if (key == null) {
            return -1;
        }
        String trimmed = key.trim();
        if (trimmed.startsWith("fx:")) {
            trimmed = trimmed.substring(3).trim();
        }
        try {
            return Integer.parseInt(trimmed);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static ShaderPackManifest.TextureDecl parseTextureDecl(JsonObject json) {
        String name = json.has("name") ? json.get("name").getAsString() : "texture";
        String path = json.has("path") ? json.get("path").getAsString() : null;
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("Texture '" + name + "' has no path");
        }
        int format = json.has("format") ? json.get("format").getAsInt() : 6;
        int width = json.has("width") ? json.get("width").getAsInt() : 1;
        int height = json.has("height") ? json.get("height").getAsInt() : 1;
        int depth = json.has("depth") ? json.get("depth").getAsInt() : 1;
        if (width <= 0 || height <= 0 || depth <= 0) {
            throw new IllegalArgumentException("Texture '" + name
                + "' has invalid size: " + width + "x" + height + "x" + depth);
        }
        boolean linear = !json.has("filter") || "linear".equals(json.get("filter").getAsString());
        boolean wrap = !json.has("wrap") || json.get("wrap").getAsBoolean();
        return new ShaderPackManifest.TextureDecl(name, path, format, width, height, depth, linear, wrap);
    }

    static ShaderPackManifest.Pass parsePass(JsonObject json) {
        String name = json.has("name") ? json.get("name").getAsString() : "pass";
        String type = json.has("type") ? json.get("type").getAsString() : "composite";
        boolean raytrace = "raytrace".equals(type);
        boolean compute = "compute".equals(type);
        String vertex = json.has("vertex") && !json.get("vertex").isJsonNull()
            ? json.get("vertex").getAsString() : null;
        String fragment = json.has("fragment") ? json.get("fragment").getAsString() : null;
        if (!raytrace && (fragment == null || fragment.isBlank())) {
            throw new IllegalArgumentException("Pass '" + name + "' has no "
                + (compute ? "compute shader" : "fragment shader"));
        }
        List<String> inputs = new ArrayList<>();
        if (json.has("inputs")) {
            for (JsonElement e : json.getAsJsonArray("inputs")) {
                inputs.add(e.getAsString());
            }
        }
        List<ShaderPackManifest.BufferDecl> buffers = new ArrayList<>();
        if (json.has("buffers")) {
            for (JsonElement e : json.getAsJsonArray("buffers")) {
                buffers.add(parseBufferDecl(e.getAsJsonObject()));
            }
        }
        int[] groups = new int[3];
        if (json.has("groups")) {
            JsonArray g = json.getAsJsonArray("groups");
            for (int i = 0; i < 3 && i < g.size(); i++) {
                groups[i] = g.get(i).getAsInt();
            }
        }
        List<String> outputs = new ArrayList<>();
        if (json.has("outputs") && json.get("outputs").isJsonArray()) {
            for (JsonElement e : json.getAsJsonArray("outputs")) {
                if (outputs.size() >= 8) {
                    break;
                }
                String s = e.getAsString();
                if (s != null && !s.isBlank()) {
                    outputs.add(s);
                }
            }
        }
        String output;
        if (json.has("output") && !json.get("output").isJsonNull()) {
            output = json.get("output").getAsString();
        } else if (!outputs.isEmpty()) {
            output = outputs.get(0);
        } else {
            output = compute ? null : "scene_color";
        }
        if (outputs.isEmpty() && output != null && !output.isBlank()) {
            outputs.add(output);
        }
        ShaderPackManifest.BlendSpec blend = parseBlend(json);
        boolean flipOutputs = !json.has("flipOutputs") || json.get("flipOutputs").getAsBoolean();
        float[] params = new float[4];
        if (json.has("params")) {
            JsonArray p = json.getAsJsonArray("params");
            for (int i = 0; i < 4 && i < p.size(); i++) {
                params[i] = p.get(i).getAsFloat();
            }
        }
        boolean enabled = !json.has("enabled") || json.get("enabled").getAsBoolean();
        return ShaderPackManifest.Pass.of(name, type, vertex, fragment, List.copyOf(inputs),
            List.copyOf(buffers), groups, output, List.copyOf(outputs), blend, flipOutputs,
            params, enabled);
    }

    private static ShaderPackManifest.BlendSpec parseBlend(JsonObject json) {
        if (!json.has("blend") || !json.get("blend").isJsonObject()) {
            return ShaderPackManifest.BlendSpec.DISABLED;
        }
        JsonObject b = json.getAsJsonObject("blend");
        boolean en = !b.has("enabled") || b.get("enabled").getAsBoolean();
        if (!en) {
            return ShaderPackManifest.BlendSpec.DISABLED;
        }
        int sc = parseBlendFactor(b, "srcColor", 11);
        int dc = parseBlendFactor(b, "dstColor", 9);
        int co = parseBlendOp(b, "colorOp", 0);
        int sa = parseBlendFactor(b, "srcAlpha", sc);
        int da = parseBlendFactor(b, "dstAlpha", dc);
        int ao = parseBlendOp(b, "alphaOp", co);
        return new ShaderPackManifest.BlendSpec(true, sc, dc, co, sa, da, ao);
    }

    private static int parseBlendFactor(JsonObject b, String key, int fallback) {
        if (!b.has(key) || b.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = b.get(key);
        if (el.getAsJsonPrimitive().isNumber()) {
            return el.getAsInt();
        }
        return switch (el.getAsString().trim().toUpperCase(Locale.ROOT)) {
            case "CONSTANT_ALPHA" -> 0;
            case "CONSTANT_COLOR" -> 1;
            case "DST_ALPHA", "DEST_ALPHA" -> 2;
            case "DST_COLOR", "DEST_COLOR" -> 3;
            case "ONE" -> 4;
            case "ONE_MINUS_CONSTANT_ALPHA" -> 5;
            case "ONE_MINUS_CONSTANT_COLOR" -> 6;
            case "ONE_MINUS_DST_ALPHA", "ONE_MINUS_DEST_ALPHA" -> 7;
            case "ONE_MINUS_DST_COLOR", "ONE_MINUS_DEST_COLOR" -> 8;
            case "ONE_MINUS_SRC_ALPHA", "INV_SRC_ALPHA" -> 9;
            case "ONE_MINUS_SRC_COLOR", "INV_SRC_COLOR" -> 10;
            case "SRC_ALPHA" -> 11;
            case "SRC_ALPHA_SAT", "SRC_ALPHA_SATURATE" -> 12;
            case "SRC_COLOR" -> 13;
            case "ZERO" -> 14;
            default -> fallback;
        };
    }

    private static int parseBlendOp(JsonObject b, String key, int fallback) {
        if (!b.has(key) || b.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = b.get(key);
        if (el.getAsJsonPrimitive().isNumber()) {
            return el.getAsInt();
        }
        return switch (el.getAsString().trim().toUpperCase(Locale.ROOT)) {
            case "ADD" -> 0;
            case "SUBTRACT", "SUB" -> 1;
            case "REVERSE_SUBTRACT", "REV_SUBTRACT" -> 2;
            case "MIN" -> 3;
            case "MAX" -> 4;
            default -> fallback;
        };
    }

    static ShaderPackManifest.BufferDecl parseBufferDecl(JsonObject json) {
        String name = json.has("name") ? json.get("name").getAsString() : "buffer";
        int stride = json.has("stride") ? json.get("stride").getAsInt() : 16;
        int count = json.has("count") ? json.get("count").getAsInt() : 1;
        String access = json.has("access") ? json.get("access").getAsString() : "uav";
        if (stride <= 0 || count <= 0) {
            throw new IllegalArgumentException("Buffer '" + name
                + "' has invalid stride/count: " + stride + "/" + count);
        }
        return new ShaderPackManifest.BufferDecl(name, stride, count, !"srv".equals(access));
    }
}
