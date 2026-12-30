package com.xgdt.dx12.shaderpack.iris;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses {@code shaders/shaders.properties} including preprocessor conditionals
 * ({@code #if}, {@code #ifdef}, {@code #ifndef}, {@code #elif}, {@code #else}, {@code #endif}).
 */
public final class IrisPropertiesParser {
    private static final Pattern DEFINED_FN = Pattern.compile("\\bdefined\\s*\\(?\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\)?");
    private static final Pattern IDENT = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]*)\\b");

    private IrisPropertiesParser() {
    }

    public record CustomTexture(String stage, String sampler, String path, List<String> extraArgs) {
    }

    public record BufferSize(String bufferName, String xToken, String yToken) {
    }

    public record BlendState(boolean enabled, String srcColor, String dstColor, String srcAlpha, String dstAlpha) {
    }

    public record AlphaTestState(boolean enabled, String function, float reference) {
    }

    public record CustomDecl(boolean isUniform, String type, String name, String expression) {
    }

    public record PropertiesData(
        Map<String, String> programEnabledExprs,
        List<CustomTexture> textures,
        Map<String, BufferSize> bufferSizes,
        Map<String, BlendState> blendStates,
        Map<String, AlphaTestState> alphaTests,
        Map<String, Boolean> flips,
        Map<String, Boolean> flags,
        Map<String, String> profiles,
        List<String> sliders,
        List<CustomDecl> declarations,
        Map<String, String> rawEntries
    ) {
        public boolean isProgramEnabled(String programName, IrisExpressionEvaluator.VarLookup lookup) {
            return evalEnabled(programEnabledExprs.get(programName), lookup);
        }
        public boolean isProgramEnabled(String programName, int dimId, IrisExpressionEvaluator.VarLookup lookup) {
            String expr = programEnabledExprs.get("world" + dimId + "/" + programName);
            return evalEnabled(expr != null ? expr : programEnabledExprs.get(programName), lookup);
        }
        private static boolean evalEnabled(String expr, IrisExpressionEvaluator.VarLookup lookup) {
            if (expr == null) return true;
            String t = expr.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(t) || "1".equals(t)) return true;
            if ("false".equals(t) || "0".equals(t)) return false;
            return IrisExpressionEvaluator.compile(expr).evalScalar(lookup) != 0.0f;
        }
    }

    public static PropertiesData parse(String source) {
        return parse(source, Map.of());
    }

    public static PropertiesData parse(String source, Map<String, String> macros) {
        Map<String, String> activeMacros = macros != null ? macros : Map.of();
        Map<String, String> programEnabled = new LinkedHashMap<>();
        List<CustomTexture> textures = new ArrayList<>(), fallbackCustom = new ArrayList<>();
        java.util.Set<String> activeCustom = new java.util.HashSet<>();
        Map<String, BufferSize> bufferSizes = new LinkedHashMap<>();
        Map<String, BlendState> blendStates = new LinkedHashMap<>();
        Map<String, AlphaTestState> alphaTests = new LinkedHashMap<>();
        Map<String, Boolean> flips = new LinkedHashMap<>();
        Map<String, Boolean> flags = new LinkedHashMap<>();
        Map<String, String> profiles = new LinkedHashMap<>();
        List<String> sliders = new ArrayList<>();
        List<CustomDecl> declarations = new ArrayList<>();
        Map<String, String> rawEntries = new LinkedHashMap<>();

        if (source == null || source.isBlank()) {
            return new PropertiesData(programEnabled, textures, bufferSizes, blendStates,
                alphaTests, flips, flags, profiles, sliders, declarations, rawEntries);
        }

        List<String> logicalLines = joinContinuations(source);
        Deque<int[]> ifStack = new ArrayDeque<>(); // [parentActive, branchTaken, currentActive]

        for (String rawLine : logicalLines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("//") || line.startsWith("/*")) continue;
            if (line.startsWith("#")) { handleDirective(line, activeMacros, ifStack); continue; }
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim();
            String value = stripInlineComment(line.substring(eq + 1)).trim();
            if (!isActive(ifStack)) {
                if (key.startsWith("customTexture.") && !value.toLowerCase(Locale.ROOT).startsWith("minecraft:")) {
                    parseTexture(key, value, fallbackCustom);
                }
                continue;
            }
            rawEntries.put(key, value);

            if (key.startsWith("program.") && key.endsWith(".enabled")) {
                String prog = key.substring("program.".length(), key.length() - ".enabled".length());
                programEnabled.put(prog, value);
            } else if (key.startsWith("texture.") || key.startsWith("customTexture.")) {
                int prev = textures.size();
                parseTexture(key, value, textures);
                if (key.startsWith("customTexture.") && textures.size() > prev) activeCustom.add(textures.get(prev).sampler());
            } else if (key.startsWith("size.buffer.")) {
                String buf = key.substring("size.buffer.".length());
                String[] parts = value.split("\\s+");
                if (parts.length >= 2) {
                    bufferSizes.put(buf, new BufferSize(buf, parts[0], parts[1]));
                }
            } else if (key.startsWith("blend.")) {
                String prog = key.substring("blend.".length());
                blendStates.put(prog, parseBlend(value));
            } else if (key.startsWith("alphaTest.")) {
                String prog = key.substring("alphaTest.".length());
                alphaTests.put(prog, parseAlphaTest(value));
            } else if (key.startsWith("flip.")) {
                String buf = key.substring("flip.".length());
                flips.put(buf, parseBool(value));
            } else if (key.startsWith("profile.")) {
                profiles.put(key.substring("profile.".length()), value);
            } else if ("sliders".equals(key)) {
                for (String tok : value.split("\\s+")) {
                    if (!tok.isEmpty()) {
                        sliders.add(tok);
                    }
                }
            } else if (key.startsWith("variable.") || key.startsWith("uniform.")) {
                parseDecl(key, value, declarations);
            } else if ("separateAo".equals(key) || "oldLighting".equals(key)
                || "shadowTerrain".equals(key) || "shadowEntities".equals(key)
                || "particles.before.deferred".equals(key)) {
                flags.put(key, parseBool(value));
            }
        }

        for (CustomTexture ft : fallbackCustom) {
            if (activeCustom.add(ft.sampler())) textures.add(ft);
        }
        return new PropertiesData(
            Map.copyOf(programEnabled),
            List.copyOf(textures),
            Map.copyOf(bufferSizes),
            Map.copyOf(blendStates),
            Map.copyOf(alphaTests),
            Map.copyOf(flips),
            Map.copyOf(flags),
            Map.copyOf(profiles),
            List.copyOf(sliders),
            List.copyOf(declarations),
            Map.copyOf(rawEntries)
        );
    }

    private static List<String> joinContinuations(String source) {
        String[] lines = source.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<String> out = new ArrayList<>(lines.length);
        StringBuilder buf = new StringBuilder();
        for (String line : lines) {
            if (line.endsWith("\\")) {
                buf.append(line, 0, line.length() - 1).append(' ');
            } else {
                buf.append(line);
                out.add(buf.toString());
                buf.setLength(0);
            }
        }
        if (buf.length() > 0) {
            out.add(buf.toString());
        }
        return out;
    }

    private static void handleDirective(String line, Map<String, String> macros, Deque<int[]> stack) {
        int sp = line.indexOf(' ');
        String dir = sp < 0 ? line : line.substring(0, sp);
        String arg = sp < 0 ? "" : stripInlineComment(line.substring(sp + 1)).trim();
        boolean parentActive = isActive(stack);
        switch (dir) {
            case "#ifdef" -> {
                boolean cond = parentActive && isMacroDefined(arg, macros);
                stack.push(new int[]{parentActive ? 1 : 0, cond ? 1 : 0, cond ? 1 : 0});
            }
            case "#ifndef" -> {
                boolean cond = parentActive && !isMacroDefined(arg, macros);
                stack.push(new int[]{parentActive ? 1 : 0, cond ? 1 : 0, cond ? 1 : 0});
            }
            case "#if" -> {
                boolean cond = parentActive && evalCondition(arg, macros);
                stack.push(new int[]{parentActive ? 1 : 0, cond ? 1 : 0, cond ? 1 : 0});
            }
            case "#elif" -> {
                if (!stack.isEmpty()) {
                    int[] top = stack.peek();
                    boolean cond = top[0] == 1 && top[1] == 0 && evalCondition(arg, macros);
                    top[2] = cond ? 1 : 0;
                    if (cond) {
                        top[1] = 1;
                    }
                }
            }
            case "#else" -> {
                if (!stack.isEmpty()) {
                    int[] top = stack.peek();
                    top[2] = (top[0] == 1 && top[1] == 0) ? 1 : 0;
                    top[1] = 1;
                }
            }
            case "#endif" -> {
                if (!stack.isEmpty()) {
                    stack.pop();
                }
            }
            default -> { }
        }
    }

    private static boolean isActive(Deque<int[]> stack) {
        return stack.isEmpty() || stack.peek()[2] == 1;
    }

    private static boolean isMacroDefined(String name, Map<String, String> macros) {
        String key = name.trim();
        return macros.containsKey(key) && !"false".equalsIgnoreCase(macros.get(key));
    }

    private static boolean evalCondition(String expr, Map<String, String> macros) {
        if (expr == null || expr.isBlank()) {
            return false;
        }
        StringBuffer sb = new StringBuffer();
        Matcher dm = DEFINED_FN.matcher(expr);
        while (dm.find()) {
            dm.appendReplacement(sb, isMacroDefined(dm.group(1), macros) ? "1" : "0");
        }
        dm.appendTail(sb);
        String expanded = sb.toString();
        sb.setLength(0);
        Matcher im = IDENT.matcher(expanded);
        while (im.find()) {
            String tok = im.group(1);
            String val = macros.get(tok);
            String repl;
            if (val != null) {
                repl = switch (val.toLowerCase(Locale.ROOT)) {
                    case "true" -> "1";
                    case "false" -> "0";
                    default -> val;
                };
            } else if ("true".equalsIgnoreCase(tok)) {
                repl = "1";
            } else {
                repl = "0";
            }
            im.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        im.appendTail(sb);
        return IrisExpressionEvaluator.compile(sb.toString()).evalScalar(name -> 0.0f) != 0.0f;
    }

    private static void parseTexture(String key, String value, List<CustomTexture> out) {
        boolean custom = key.startsWith("customTexture.");
        String rest = key.substring(custom ? "customTexture.".length() : "texture.".length());
        int dot = custom ? -1 : rest.lastIndexOf('.');
        if (dot > 0 && isDigits(rest.substring(dot + 1))) {
            int prev = rest.lastIndexOf('.', dot - 1);
            if (prev > 0) dot = prev;
        }
        String stage = dot < 0 ? "all" : rest.substring(0, dot);
        String sampler = dot < 0 ? rest : rest.substring(dot + 1);
        String[] parts = value.split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty() || sampler.isEmpty()) {
            return;
        }
        List<String> extra = parts.length > 1 ? List.of(java.util.Arrays.copyOfRange(parts, 1, parts.length)) : List.of();
        out.add(new CustomTexture(stage, sampler, parts[0], extra));
    }

    private static BlendState parseBlend(String value) {
        if (value.equalsIgnoreCase("off")) {
            return new BlendState(false, "", "", "", "");
        }
        String[] p = value.split("\\s+");
        if (p.length >= 4) {
            return new BlendState(true, p[0], p[1], p[2], p[3]);
        }
        if (p.length >= 2) {
            return new BlendState(true, p[0], p[1], p[0], p[1]);
        }
        return new BlendState(false, "", "", "", "");
    }

    private static AlphaTestState parseAlphaTest(String value) {
        if (value.equalsIgnoreCase("off")) {
            return new AlphaTestState(false, "OFF", 0.0f);
        }
        String[] p = value.split("\\s+");
        String fn = p.length > 0 ? p[0] : "GREATER";
        float ref = 0.0f;
        if (p.length > 1) {
            try {
                ref = Float.parseFloat(p[1]);
            } catch (NumberFormatException ignored) { }
        }
        return new AlphaTestState(true, fn, ref);
    }

    private static void parseDecl(String key, String value, List<CustomDecl> out) {
        boolean isUniform = key.startsWith("uniform.");
        String rest = key.substring(isUniform ? "uniform.".length() : "variable.".length());
        int dot = rest.indexOf('.');
        if (dot <= 0 || dot >= rest.length() - 1) {
            return;
        }
        String type = rest.substring(0, dot).trim().toLowerCase(Locale.ROOT);
        String name = rest.substring(dot + 1).trim();
        out.add(new CustomDecl(isUniform, type, name, value));
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false;
        return true;
    }

    private static boolean parseBool(String value) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        return "true".equals(v) || "1".equals(v);
    }

    private static String stripInlineComment(String s) {
        int idx = s.indexOf("//");
        return idx >= 0 ? s.substring(0, idx) : s;
    }
}
