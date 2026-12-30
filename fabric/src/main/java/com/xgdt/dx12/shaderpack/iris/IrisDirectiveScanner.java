package com.xgdt.dx12.shaderpack.iris;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scans Iris/OptiFine GLSL sources for {@code const} and comment configuration directives.
 */
public final class IrisDirectiveScanner {
    private static final String TEX = "(?:colortex(\\d+)|gaux([1-4]))";
    private static final Pattern CONST_FORMAT = Pattern.compile(
        "const\\s+int\\s+" + TEX + "Format\\s*=\\s*([A-Z0-9_]+)\\s*;");
    private static final Pattern COMMENT_FORMAT = Pattern.compile(
        "/\\*\\s*" + TEX + "Format\\s*:\\s*([A-Z0-9_]+)\\s*\\*/");
    private static final Pattern CONST_CLEAR = Pattern.compile(
        "const\\s+bool\\s+" + TEX + "Clear\\s*=\\s*(true|false)\\s*;");
    private static final Pattern CONST_CLEAR_COLOR = Pattern.compile(
        "const\\s+vec4\\s+" + TEX + "ClearColor\\s*=\\s*vec4\\s*\\(([^)]+)\\)\\s*;");
    private static final Pattern CONST_MIPMAP = Pattern.compile(
        "const\\s+bool\\s+" + TEX + "MipmapEnabled\\s*=\\s*(true|false)\\s*;");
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
    private static final Pattern INCLUDE_DIR = Pattern.compile(
        "^\\s*#\\s*include\\s+\"([^\"]+)\"", Pattern.MULTILINE);
    private static final Pattern PP_DIR = Pattern.compile(
        "^\\s*#\\s*(if|ifdef|ifndef|elif|else|endif|define|undef)\\b(.*)$");
    private static final Pattern PP_DEFINE = Pattern.compile(
        "^([A-Za-z_][A-Za-z0-9_]*)(?:[ \\t]+(.*))?$");
    private static final Pattern DEFINED_FN = Pattern.compile(
        "\\bdefined\\s*\\(?\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)?");
    private static final Pattern IDENT = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]*)\\b");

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

    public static ScanResult scanWithIncludes(String path, String source,
                                              Function<String, String> fileReader, Set<String> visited) {
        if (source == null || source.isEmpty()) return ScanResult.empty();
        String normPath = path == null ? "" : path.replace('\\', '/');
        if (!normPath.isEmpty() && visited != null && !visited.add(normPath)) {
            return ScanResult.empty();
        }
        ScanResult merged = ScanResult.empty();
        if (fileReader != null) {
            Matcher m = INCLUDE_DIR.matcher(source);
            while (m.find()) {
                String incPath = resolveIncludePath(normPath, m.group(1));
                if (visited != null && visited.contains(incPath)) continue;
                String incSrc = fileReader.apply(incPath);
                if (incSrc != null) {
                    merged = merged.merge(scanWithIncludes(incPath, incSrc, fileReader, visited));
                }
            }
        }
        return merged.merge(scan(source));
    }

    private static String resolveIncludePath(String parentPath, String target) {
        String t = target.trim().replace('\\', '/');
        if (t.startsWith("/")) {
            t = t.substring(1);
            return t.startsWith("shaders/") ? t : "shaders/" + t;
        }
        if (t.startsWith("shaders/")) return t;
        int slash = parentPath.lastIndexOf('/');
        String dir = slash >= 0 ? parentPath.substring(0, slash + 1) : "shaders/";
        return normalizeRelativePath(dir + t);
    }

    private static String normalizeRelativePath(String path) {
        String[] parts = path.split("/");
        java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
        for (String p : parts) {
            if (p.isEmpty() || ".".equals(p)) continue;
            if ("..".equals(p)) {
                if (!stack.isEmpty()) stack.removeLast();
            } else {
                stack.addLast(p);
            }
        }
        return String.join("/", stack);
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
        while (m.find()) formats.put(slot(m), m.group(3));
        m = COMMENT_FORMAT.matcher(source);
        while (m.find()) formats.putIfAbsent(slot(m), m.group(3));
        m = CONST_CLEAR.matcher(source);
        while (m.find()) clears.put(slot(m), Boolean.parseBoolean(m.group(3)));
        m = CONST_CLEAR_COLOR.matcher(source);
        while (m.find()) clearColors.put(slot(m), parseVec4(m.group(3)));
        m = CONST_MIPMAP.matcher(source);
        while (m.find()) mipmaps.put(slot(m), Boolean.parseBoolean(m.group(3)));

        ShadowConfig shadow = scanShadowConfig(source);
        Integer shadowRes = shadow.resolution() != null ? shadow.resolution() : parseIntMatch(SHADOW_RES, source);
        Float shadowDist = shadow.distance() != null ? shadow.distance() : parseFloatMatch(SHADOW_DIST, source);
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

    private record ShadowConfig(Integer resolution, Float distance) {
    }

    private static ShadowConfig scanShadowConfig(String source) {
        Map<String, String> macros = new LinkedHashMap<>();
        Deque<int[]> stack = new ArrayDeque<>();
        Integer res = null;
        Float dist = null;
        for (String raw : source.split("\\r?\\n")) {
            String line = stripLineComment(raw).trim();
            if (line.isEmpty()) continue;
            if (line.charAt(0) == '#') {
                handlePreprocessorLine(line, macros, stack);
                continue;
            }
            if (!isBranchActive(stack)) continue;
            if (res == null) {
                Matcher rm = SHADOW_RES.matcher(line);
                if (rm.find()) res = Integer.parseInt(rm.group(1));
            }
            if (dist == null) {
                Matcher dm = SHADOW_DIST.matcher(line);
                if (dm.find()) dist = Float.parseFloat(dm.group(1));
            }
            if (res != null && dist != null) break;
        }
        return new ShadowConfig(res, dist);
    }

    private static void handlePreprocessorLine(String line, Map<String, String> macros, Deque<int[]> stack) {
        Matcher m = PP_DIR.matcher(line);
        if (!m.matches()) return;
        String kw = m.group(1);
        String arg = m.group(2).trim();
        boolean parent = isBranchActive(stack);
        switch (kw) {
            case "if" -> pushBranch(stack, parent, parent && evalPpCondition(arg, macros));
            case "ifdef" -> pushBranch(stack, parent, parent && macros.containsKey(firstIdent(arg)));
            case "ifndef" -> pushBranch(stack, parent, parent && !macros.containsKey(firstIdent(arg)));
            case "elif" -> updateBranch(stack, !stack.isEmpty() && stack.peek()[0] == 1
                && stack.peek()[1] == 0 && evalPpCondition(arg, macros));
            case "else" -> updateBranch(stack, !stack.isEmpty() && stack.peek()[0] == 1
                && stack.peek()[1] == 0);
            case "endif" -> { if (!stack.isEmpty()) stack.pop(); }
            case "define" -> {
                if (!parent) return;
                Matcher dm = PP_DEFINE.matcher(arg);
                if (!dm.matches()) return;
                String name = dm.group(1);
                String rest = dm.group(2);
                if (rest == null || rest.isBlank()) {
                    macros.put(name, "1");
                } else {
                    String val = rest.trim();
                    if (val.matches("[-+]?(?:\\d+\\.\\d*|\\.\\d+|\\d+)[fF]")) {
                        val = val.substring(0, val.length() - 1);
                    }
                    macros.put(name, val);
                }
            }
            case "undef" -> { if (parent) macros.remove(firstIdent(arg)); }
            default -> { }
        }
    }

    private static boolean isBranchActive(Deque<int[]> stack) {
        return stack.isEmpty() || stack.peek()[2] == 1;
    }

    private static void pushBranch(Deque<int[]> stack, boolean parent, boolean cond) {
        stack.push(new int[]{parent ? 1 : 0, cond ? 1 : 0, cond ? 1 : 0});
    }

    private static void updateBranch(Deque<int[]> stack, boolean cond) {
        if (stack.isEmpty()) return;
        int[] top = stack.peek();
        top[2] = cond ? 1 : 0;
        if (cond) top[1] = 1;
    }

    private static String firstIdent(String s) {
        Matcher m = IDENT.matcher(s);
        return m.find() ? m.group(1) : "";
    }

    private static String stripLineComment(String s) {
        int sl = s.indexOf("//");
        String noLine = sl >= 0 ? s.substring(0, sl) : s;
        return noLine.indexOf("/*") >= 0 ? noLine.replaceAll("/\\*.*?\\*/", "") : noLine;
    }

    private static boolean evalPpCondition(String expr, Map<String, String> macros) {
        if (expr == null || expr.isBlank()) return false;
        try {
            StringBuffer sb = new StringBuffer();
            Matcher dm = DEFINED_FN.matcher(expr);
            while (dm.find()) {
                dm.appendReplacement(sb, macros.containsKey(dm.group(1)) ? "1" : "0");
            }
            dm.appendTail(sb);
            String expanded = sb.toString();
            sb.setLength(0);
            Matcher im = IDENT.matcher(expanded);
            while (im.find()) {
                String tok = im.group(1);
                String val = macros.get(tok);
                String repl = val != null ? switch (val.toLowerCase(Locale.ROOT)) {
                    case "true" -> "1";
                    case "false" -> "0";
                    default -> val;
                } : ("true".equalsIgnoreCase(tok) ? "1" : "0");
                im.appendReplacement(sb, Matcher.quoteReplacement(repl));
            }
            im.appendTail(sb);
            return IrisExpressionEvaluator.compile(sb.toString()).evalScalar(n -> 0.0f) != 0.0f;
        } catch (RuntimeException e) {
            return false;
        }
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

    private static int slot(Matcher m) {
        return m.group(1) != null ? Integer.parseInt(m.group(1)) : 3 + Integer.parseInt(m.group(2));
    }

    private static Boolean parseBoolMatch(Pattern p, String src) {
        Matcher m = p.matcher(src);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : null;
    }
}
