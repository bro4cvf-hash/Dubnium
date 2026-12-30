package com.xgdt.dx12.shaderpack.iris;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scans Iris/OptiFine GLSL sources for {@code const} and comment configuration directives.
 */
public final class IrisDirectiveScanner {
    private static final Pattern CONST_FORMAT = Pattern.compile(
        "const\\s+int\\s+colortex(\\d+)Format\\s*=\\s*([A-Z0-9_]+)\\s*;");
    private static final Pattern COMMENT_FORMAT = Pattern.compile(
        "/\\*\\s*colortex(\\d+)Format\\s*:\\s*([A-Z0-9_]+)\\s*\\*/");
    private static final Pattern CONST_CLEAR = Pattern.compile(
        "const\\s+bool\\s+colortex(\\d+)Clear\\s*=\\s*(true|false)\\s*;");
    private static final Pattern CONST_CLEAR_COLOR = Pattern.compile(
        "const\\s+vec4\\s+colortex(\\d+)ClearColor\\s*=\\s*vec4\\s*\\(([^)]+)\\)\\s*;");
    private static final Pattern CONST_MIPMAP = Pattern.compile(
        "const\\s+bool\\s+colortex(\\d+)MipmapEnabled\\s*=\\s*(true|false)\\s*;");
    private static final Pattern SHADOW_RES = Pattern.compile(
        "const\\s+int\\s+shadowMapResolution\\s*=\\s*(\\d+)\\s*;");
    private static final Pattern SHADOW_DIST = Pattern.compile(
        "const\\s+float\\s+shadowDistance\\s*=\\s*([-+]?[0-9]*\\.?[0-9]+)\\s*f?\\s*;");
    private static final Pattern SUN_ROT = Pattern.compile(
        "const\\s+float\\s+sunPathRotation\\s*=\\s*([-+]?[0-9]*\\.?[0-9]+)\\s*f?\\s*;");
    private static final Pattern NOISE_RES = Pattern.compile(
        "const\\s+int\\s+noiseTextureResolution\\s*=\\s*(\\d+)\\s*;");
    private static final Pattern SHADOW_MIPMAP = Pattern.compile(
        "const\\s+bool\\s+generateShadowMipmap\\s*=\\s*(true|false)\\s*;");

    private IrisDirectiveScanner() {
    }

    public record ScanResult(
        Map<Integer, String> colortexFormats,
        Map<Integer, Boolean> colortexClear,
        Map<Integer, float[]> colortexClearColors,
        Map<Integer, Boolean> colortexMipmaps,
        Integer shadowMapResolution,
        Float shadowDistance,
        Float sunPathRotation,
        Integer noiseTextureResolution,
        Boolean generateShadowMipmap
    ) {
        public static ScanResult empty() {
            return new ScanResult(Map.of(), Map.of(), Map.of(), Map.of(), null, null, null, null, null);
        }

        public ScanResult merge(ScanResult other) {
            if (other == null) {
                return this;
            }
            Map<Integer, String> fmts = new LinkedHashMap<>(colortexFormats);
            fmts.putAll(other.colortexFormats);
            Map<Integer, Boolean> clr = new LinkedHashMap<>(colortexClear);
            clr.putAll(other.colortexClear);
            Map<Integer, float[]> clrCol = new LinkedHashMap<>(colortexClearColors);
            clrCol.putAll(other.colortexClearColors);
            Map<Integer, Boolean> mips = new LinkedHashMap<>(colortexMipmaps);
            mips.putAll(other.colortexMipmaps);
            return new ScanResult(
                Map.copyOf(fmts),
                Map.copyOf(clr),
                Map.copyOf(clrCol),
                Map.copyOf(mips),
                other.shadowMapResolution != null ? other.shadowMapResolution : shadowMapResolution,
                other.shadowDistance != null ? other.shadowDistance : shadowDistance,
                other.sunPathRotation != null ? other.sunPathRotation : sunPathRotation,
                other.noiseTextureResolution != null ? other.noiseTextureResolution : noiseTextureResolution,
                other.generateShadowMipmap != null ? other.generateShadowMipmap : generateShadowMipmap
            );
        }
    }

    public static ScanResult scan(String source) {
        if (source == null || source.isEmpty()) {
            return ScanResult.empty();
        }
        Map<Integer, String> formats = new LinkedHashMap<>();
        Map<Integer, Boolean> clears = new LinkedHashMap<>();
        Map<Integer, float[]> clearColors = new LinkedHashMap<>();
        Map<Integer, Boolean> mipmaps = new LinkedHashMap<>();

        Matcher m = CONST_FORMAT.matcher(source);
        while (m.find()) {
            formats.put(Integer.parseInt(m.group(1)), m.group(2));
        }
        m = COMMENT_FORMAT.matcher(source);
        while (m.find()) {
            formats.putIfAbsent(Integer.parseInt(m.group(1)), m.group(2));
        }
        m = CONST_CLEAR.matcher(source);
        while (m.find()) {
            clears.put(Integer.parseInt(m.group(1)), Boolean.parseBoolean(m.group(2)));
        }
        m = CONST_CLEAR_COLOR.matcher(source);
        while (m.find()) {
            clearColors.put(Integer.parseInt(m.group(1)), parseVec4(m.group(2)));
        }
        m = CONST_MIPMAP.matcher(source);
        while (m.find()) {
            mipmaps.put(Integer.parseInt(m.group(1)), Boolean.parseBoolean(m.group(2)));
        }

        Integer shadowRes = parseIntMatch(SHADOW_RES, source);
        Float shadowDist = parseFloatMatch(SHADOW_DIST, source);
        Float sunRot = parseFloatMatch(SUN_ROT, source);
        Integer noiseRes = parseIntMatch(NOISE_RES, source);
        Boolean shadowMip = parseBoolMatch(SHADOW_MIPMAP, source);

        return new ScanResult(
            Map.copyOf(formats),
            Map.copyOf(clears),
            Map.copyOf(clearColors),
            Map.copyOf(mipmaps),
            shadowRes,
            shadowDist,
            sunRot,
            noiseRes,
            shadowMip
        );
    }

    private static float[] parseVec4(String raw) {
        String[] parts = raw.split(",");
        float[] out = new float[]{0.0f, 0.0f, 0.0f, 1.0f};
        if (parts.length == 1) {
            float v = parseSafeFloat(parts[0]);
            return new float[]{v, v, v, v};
        }
        for (int i = 0; i < Math.min(4, parts.length); i++) {
            out[i] = parseSafeFloat(parts[i]);
        }
        return out;
    }

    private static float parseSafeFloat(String s) {
        try {
            String t = s.trim();
            if (t.endsWith("f") || t.endsWith("F")) {
                t = t.substring(0, t.length() - 1);
            }
            return Float.parseFloat(t);
        } catch (NumberFormatException e) {
            return 0.0f;
        }
    }

    private static Integer parseIntMatch(Pattern p, String src) {
        Matcher m = p.matcher(src);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    private static Float parseFloatMatch(Pattern p, String src) {
        Matcher m = p.matcher(src);
        return m.find() ? Float.parseFloat(m.group(1)) : null;
    }

    private static Boolean parseBoolMatch(Pattern p, String src) {
        Matcher m = p.matcher(src);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : null;
    }
}
