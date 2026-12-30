package com.xgdt.dx12.shaderpack.iris;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Helper for Iris custom textures, {@code .mcmeta} filter/wrap sidecars, 3D {@code .dat} LUT
 * metadata, stage-scoped {@code texture.<stage>.<sampler>} overrides, {@code flip.<prog>.<buf>},
 * and {@code // DX12_DRAWBUFFERS:} markers.
 */
final class IrisTextureAssetHelper {
    private static final int FMT_R8_UNORM = 0;
    private static final int FMT_RG8_UNORM = 2;
    private static final int FMT_RGB8_UNORM = 4;
    private static final int FMT_RGBA8_UNORM = 6;
    private static final int FMT_R16_FLOAT = 40;
    private static final int FMT_RG16_FLOAT = 41;
    private static final int FMT_RGB16_FLOAT = 42;
    private static final int FMT_RGBA16_FLOAT = 43;
    private static final Pattern RT_SAMPLER_NAME = Pattern.compile(
        "^(?:colortex\\d+|depthtex\\d+|gcolor|gdepth|gnormal|composite|gaux\\d+)(?:\\.\\d+)?$",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern SAMPLER_3D_GLSL = Pattern.compile(
        "\\buniform\\s+sampler3D\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern TEXTURE_3D_HLSL = Pattern.compile(
        "\\bTexture3D\\s*(?:<[^>]*>)?\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");
    private static final Pattern VS_IN_LAYOUT = Pattern.compile(
        "^\\s*layout\\s*\\([^)]*\\blocation\\s*=\\s*(\\d+)[^)]*\\)\\s*"
            + "(?:(?:flat|noperspective|smooth|centroid|lowp|mediump|highp)\\s+)*"
            + "in\\s+[A-Za-z_][A-Za-z0-9_]*\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[[^]]*])?\\s*;");

    private IrisTextureAssetHelper() {
    }

    static JsonArray buildTexturesJson(IrisPropertiesParser.PropertiesData props,
                                       Function<String, String> fileReader) {
        JsonArray arr = new JsonArray();
        if (props == null) return arr;
        Set<String> seen = new LinkedHashSet<>();
        for (IrisPropertiesParser.CustomTexture t : props.textures()) {
            if (t.path() == null || t.path().isBlank() || isMinecraftResource(t.path())) continue;
            String key = textureKey(t);
            if (!seen.add(key)) continue;
            String path = normalizeTexturePath(t.path());
            if ("all".equals(t.stage()) && !"noise".equalsIgnoreCase(t.sampler())
                && fileReader != null && fileReader.apply(path) == null) {
                continue;
            }
            boolean linear = true;
            boolean wrap = true;
            String mcmeta = fileReader == null ? null : fileReader.apply(path + ".mcmeta");
            if (mcmeta != null && !mcmeta.isBlank()) {
                boolean[] fw = parseMcmeta(mcmeta);
                linear = fw[0];
                wrap = fw[1];
            }
            JsonObject o = new JsonObject();
            o.addProperty("name", key);
            o.addProperty("path", path);
            TexSpec spec = parseExtraTexSpec(t.extraArgs());
            o.addProperty("format", spec.formatOrdinal);
            o.addProperty("width", spec.width);
            o.addProperty("height", spec.height);
            o.addProperty("depth", spec.depth);
            if (spec.volume) o.addProperty("volume", true);
            o.addProperty("filter", linear ? "linear" : "nearest");
            o.addProperty("wrap", wrap);
            arr.add(o);
        }
        return arr;
    }

    static Set<String> extractSampler3dNames(String... sources) {
        Set<String> out = new LinkedHashSet<>();
        for (String src : sources) {
            if (src == null || src.isEmpty()) continue;
            Matcher mg = SAMPLER_3D_GLSL.matcher(src);
            while (mg.find()) out.add(mg.group(1).toLowerCase(Locale.ROOT));
            Matcher mh = TEXTURE_3D_HLSL.matcher(src);
            while (mh.find()) out.add(mh.group(1).toLowerCase(Locale.ROOT));
        }
        return out.isEmpty() ? Set.of() : out;
    }

    static List<String> resolvePassInputs(IrisShaderPackDetector.StageEntry entry,
                                          List<String> samplers, String prevOutput,
                                          IrisPropertiesParser.PropertiesData props) {
        return resolvePassInputs(entry, samplers, prevOutput, props, Set.of());
    }

    static List<String> resolvePassInputs(IrisShaderPackDetector.StageEntry entry,
                                          List<String> samplers, String prevOutput,
                                          IrisPropertiesParser.PropertiesData props,
                                          Set<String> sampler3dNames) {
        if (samplers == null || samplers.isEmpty()) return List.of(prevOutput);
        Map<String, String> overrides = new HashMap<>();
        Map<String, Integer> priorities = new HashMap<>();
        Set<String> s3d = sampler3dNames == null ? Set.of() : sampler3dNames;
        if (props != null) {
            for (IrisPropertiesParser.CustomTexture t : props.textures()) {
                if (t.path() == null || t.path().isBlank() || isMinecraftResource(t.path())) continue;
                String key = textureKey(t);
                if ("all".equals(t.stage())) {
                    if ("noise".equalsIgnoreCase(t.sampler())) {
                        putIfHigher(overrides, priorities, "noisetex", "texture:" + key, 1);
                    }
                    continue;
                }
                boolean isRt = isRtSamplerName(t.sampler());
                boolean isVol = isVolumeTexture(t.extraArgs());
                if (isRt && isVol) {
                    String base = baseSamplerName(t.sampler());
                    if (!s3d.contains(t.sampler().toLowerCase(Locale.ROOT))
                        && !s3d.contains(base.toLowerCase(Locale.ROOT))) {
                        continue;
                    }
                    int prio = stageMatchPriority(t.stage(), entry, false);
                    if (prio > 0) {
                        putIfHigher(overrides, priorities, base, "texture:" + key, prio);
                    }
                    continue;
                }
                int prio = stageMatchPriority(t.stage(), entry, isRt);
                if (prio > 0) {
                    putIfHigher(overrides, priorities, t.sampler(), "texture:" + key, prio);
                }
            }
        }
        List<String> inputs = new ArrayList<>(samplers.size());
        for (String sampler : samplers) {
            String endpoint = IrisUniformAdapter.resolveSamplerEndpoint(sampler, overrides);
            inputs.add("scene_color".equals(endpoint) && !"scene_color".equals(prevOutput) ? prevOutput : endpoint);
        }
        return inputs;
    }

    static Boolean resolvePassFlip(String passName, List<String> outputs, Map<String, Boolean> flips) {
        if (flips == null || flips.isEmpty() || passName == null) return null;
        boolean sawFalse = false;
        if (outputs != null) {
            for (String out : outputs) {
                if (out == null || !out.startsWith("fx:")) continue;
                Boolean v = flips.get(passName + ".colortex" + out.substring(3).trim());
                if (Boolean.TRUE.equals(v)) return Boolean.TRUE;
                if (Boolean.FALSE.equals(v)) sawFalse = true;
            }
        }
        if (sawFalse) return Boolean.FALSE;
        return flips.get(passName);
    }

    static String prependDrawBuffersMarker(String hlsl, List<Integer> drawBuffers) {
        if (hlsl == null || drawBuffers == null || drawBuffers.isEmpty()) return hlsl;
        StringBuilder sb = new StringBuilder(hlsl.length() + 32);
        sb.append("// DX12_DRAWBUFFERS: ");
        for (int i = 0; i < drawBuffers.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(drawBuffers.get(i));
        }
        sb.append('\n').append(hlsl);
        return sb.toString();
    }

    static Map<Integer, String> extractVsInAttrRoles(String glsl) {
        if (glsl == null || glsl.isEmpty()) return Map.of();
        Map<Integer, String> roles = new TreeMap<>();
        for (String line : glsl.split("\n", -1)) {
            if (line.isEmpty() || line.trim().startsWith("//")) continue;
            Matcher m = VS_IN_LAYOUT.matcher(line);
            if (m.find()) {
                int loc = Integer.parseInt(m.group(1));
                roles.putIfAbsent(loc, canonicalAttrRole(m.group(2)));
            }
        }
        return roles.isEmpty() ? Map.of() : Collections.unmodifiableMap(roles);
    }

    static String prependVsAttrsMarker(String hlsl, Map<Integer, String> attrs) {
        if (hlsl == null || attrs == null || attrs.isEmpty()) return hlsl;
        Map<Integer, String> sorted = attrs instanceof TreeMap<Integer, String> ? attrs : new TreeMap<>(attrs);
        StringBuilder sb = new StringBuilder(hlsl.length() + 64);
        sb.append("// DX12_VS_ATTRS: ");
        boolean first = true;
        for (Map.Entry<Integer, String> e : sorted.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        sb.append('\n').append(hlsl);
        return sb.toString();
    }

    static String prependFsSamplersMarker(String hlsl, List<String> samplers) {
        if (hlsl == null || samplers == null || samplers.isEmpty()) return hlsl;
        StringBuilder sb = new StringBuilder(hlsl.length() + 64);
        sb.append("// DX12_FS_SAMPLERS: ");
        for (int i = 0; i < samplers.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(i).append('=').append(samplers.get(i));
        }
        sb.append('\n').append(hlsl);
        return sb.toString();
    }

    private static String canonicalAttrRole(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "vaposition", "_dx12_glvertex", "_dx12_vertex", "gl_vertex", "position", "pos" -> "position";
            case "vacolor", "_dx12_glcolor", "_dx12_color", "gl_color", "color", "colour" -> "color";
            case "vauv0", "_dx12_gltexcoord0", "_dx12_texcoord0", "gl_multitexcoord0", "texcoord", "uv0" -> "uv0";
            case "vauv2", "_dx12_gltexcoord1", "_dx12_texcoord1", "gl_multitexcoord1", "lmcoord", "uv2", "lightmap" -> "uv2";
            case "vanormal", "_dx12_glnormal", "_dx12_normal", "gl_normal", "normal" -> "normal";
            default -> lower;
        };
    }

    static boolean isMinecraftResource(String path) {
        return path != null && path.trim().toLowerCase(Locale.ROOT).startsWith("minecraft:");
    }

    private static String textureKey(IrisPropertiesParser.CustomTexture t) {
        return "all".equals(t.stage()) ? t.sampler() : (t.stage() + "." + t.sampler());
    }

    private static String normalizeTexturePath(String raw) {
        String tp = raw.trim().replace('\\', '/').replaceFirst("^(?:\\./|/)+", "");
        return tp.startsWith("shaders/") ? tp : "shaders/" + tp;
    }

    private static void putIfHigher(Map<String, String> overrides, Map<String, Integer> priorities,
                                    String sampler, String target, int prio) {
        int prev = priorities.getOrDefault(sampler, 0);
        if (prio >= prev) {
            priorities.put(sampler, prio);
            overrides.put(sampler, target);
        }
    }

    private static int stageMatchPriority(String texStage, IrisShaderPackDetector.StageEntry entry, boolean exactOnly) {
        if (texStage == null || entry == null) return 0;
        int best = 0;
        for (String tok : texStage.split("/")) {
            String t = tok.trim();
            if (t.isEmpty()) continue;
            if (t.equalsIgnoreCase(entry.name())) return 2;
            if (!exactOnly && t.equalsIgnoreCase(entry.stageType())) best = 1;
        }
        return best;
    }

    private static String baseSamplerName(String sampler) {
        if (sampler == null) return "";
        int dot = sampler.indexOf('.');
        return dot > 0 ? sampler.substring(0, dot) : sampler;
    }

    private static boolean isRtSamplerName(String sampler) {
        return sampler != null && RT_SAMPLER_NAME.matcher(sampler.trim()).matches();
    }

    private static boolean isVolumeTexture(List<String> extraArgs) {
        if (extraArgs == null || extraArgs.isEmpty()) return false;
        for (String arg : extraArgs) {
            if (arg != null && "TEXTURE_3D".equalsIgnoreCase(arg.trim())) return true;
        }
        return false;
    }

    private static boolean[] parseMcmeta(String json) {
        boolean linear = true;
        boolean wrap = true;
        try {
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            if (root.has("texture") && root.get("texture").isJsonObject()) {
                JsonObject tex = root.getAsJsonObject("texture");
                if (tex.has("blur")) linear = tex.get("blur").getAsBoolean();
                if (tex.has("clamp")) wrap = !tex.get("clamp").getAsBoolean();
            }
        } catch (RuntimeException ignored) {
            // Keep default linear/wrap on malformed .mcmeta sidecars
        }
        return new boolean[]{linear, wrap};
    }

    private record TexSpec(int formatOrdinal, int width, int height, int depth, boolean volume) {
    }

    private static TexSpec parseExtraTexSpec(List<String> extraArgs) {
        if (extraArgs == null || extraArgs.size() < 4) {
            return new TexSpec(FMT_RGBA8_UNORM, 1, 1, 1, false);
        }
        String kind = extraArgs.get(0).trim().toUpperCase(Locale.ROOT);
        boolean is3d = "TEXTURE_3D".equals(kind);
        if (!is3d && !"TEXTURE_2D".equals(kind)) {
            return new TexSpec(FMT_RGBA8_UNORM, 1, 1, 1, false);
        }
        int fmt = mapIrisTextureFormat(extraArgs.get(1));
        int w = parsePositiveInt(extraArgs.get(2), 1);
        int h = parsePositiveInt(extraArgs.get(3), 1);
        int d = is3d && extraArgs.size() >= 5 ? parsePositiveInt(extraArgs.get(4), 1) : 1;
        return new TexSpec(fmt, w, h, d, is3d && d > 1);
    }

    private static int mapIrisTextureFormat(String token) {
        if (token == null) return FMT_RGBA8_UNORM;
        return switch (token.trim().toUpperCase(Locale.ROOT)) {
            case "R8", "R8_UNORM", "RED" -> FMT_R8_UNORM;
            case "RG8", "RG8_UNORM", "RG" -> FMT_RG8_UNORM;
            case "RGB8", "RGB8_UNORM", "RGB" -> FMT_RGB8_UNORM;
            case "R16F", "R16_FLOAT" -> FMT_R16_FLOAT;
            case "RG16F", "RG16_FLOAT" -> FMT_RG16_FLOAT;
            case "RGB16F", "RGB16_FLOAT" -> FMT_RGB16_FLOAT;
            case "RGBA16F", "RGBA16_FLOAT" -> FMT_RGBA16_FLOAT;
            default -> FMT_RGBA8_UNORM;
        };
    }

    private static int parsePositiveInt(String token, int fallback) {
        try {
            int v = Integer.parseInt(token.trim());
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
