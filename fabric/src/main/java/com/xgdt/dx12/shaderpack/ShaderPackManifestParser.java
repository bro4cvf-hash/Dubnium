package com.xgdt.dx12.shaderpack;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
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
        return ShaderPackManifest.of(version, List.copyOf(passes), List.copyOf(textures),
            replacesVanillaSky);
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
        String output = compute ? null
            : json.has("output") ? json.get("output").getAsString() : "scene_color";
        float[] params = new float[4];
        if (json.has("params")) {
            JsonArray p = json.getAsJsonArray("params");
            for (int i = 0; i < 4 && i < p.size(); i++) {
                params[i] = p.get(i).getAsFloat();
            }
        }
        boolean enabled = !json.has("enabled") || json.get("enabled").getAsBoolean();
        return ShaderPackManifest.Pass.of(name, type, vertex, fragment, List.copyOf(inputs),
            List.copyOf(buffers), groups, output, params, enabled);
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
