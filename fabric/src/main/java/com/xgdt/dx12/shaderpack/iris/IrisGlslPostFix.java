package com.xgdt.dx12.shaderpack.iris;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Declaration parsing, Vulkan location assignment, {@code MC_VERSION} branch evaluation,
 * and GLSL/HLSL post-fixes extracted from {@link IrisGlslCompatRewriter} to keep both files small.
 */
final class IrisGlslPostFix {
    private static final Pattern IO_VAR_DECL = Pattern.compile(
        "^((?:(?:flat|noperspective|smooth|centroid|invariant|lowp|mediump|highp)\\s+)*"
            + "(in|out)\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+)([^;]+);\\s*(?://.*|/\\*.*\\*/\\s*)?$");
    private static final Pattern UNIFORM_MULTI_DECL = Pattern.compile(
        "^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?uniform\\s+((?:lowp|mediump|highp)\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s+([^;{]+);\\s*(?://.*|/\\*.*\\*/\\s*)?$");
    private static final Pattern SIMPLE_IDENT_ARRAY = Pattern.compile(
        "^([A-Za-z_][A-Za-z0-9_]*)\\s*(\\[[^]]*])?$");
    private static final Pattern MC_VERSION_IF = Pattern.compile(
        "^\\s*#\\s*(?:el)?if\\s+MC_VERSION\\s*(>=|<=|>|<|==|!=)\\s*(\\d+)\\s*(?://.*)?$");
    private static final Pattern LOCAL_TEXTURE_DECL = Pattern.compile(
        "\\b(?:float|int|uint|bool|vec[234]|ivec[234]|uvec[234]|bvec[234]|mat[234](?:x[234])?|[iu]?sampler\\w*)\\s+texture\\b(?!\\s*\\()");
    private static final Pattern TEXTURE_VAR_REF = Pattern.compile("\\btexture\\b(?!\\s*\\()");
    private static final Pattern MAIN_SIG = Pattern.compile("^\\s*void\\s+main\\s*\\(\\s*\\)");
    private static final Pattern LOCAL_DECL_NAME = Pattern.compile(
        "\\b(?:float|int|uint|bool|vec[234]|ivec[234]|uvec[234]|bvec[234]|mat[234](?:x[234])?)\\s+([A-Za-z_][A-Za-z0-9_]*)\\b");

    /** Emits #define for unshadowed custom uniforms (live in global inits) and scoped vars for shadowed ones. */
    static void emitScopedCustomUniforms(StringBuilder out, List<String> bodyLines, List<String[]> customDecls,
                                         Map<String, Integer> slots, Map<String, String> types) {
        if (customDecls.isEmpty()) return;
        java.util.Set<String> declared = new java.util.HashSet<>();
        for (String line : bodyLines) {
            String tr = line.trim();
            if (tr.startsWith("//") || tr.startsWith("#")) continue;
            Matcher m = LOCAL_DECL_NAME.matcher(line);
            while (m.find()) declared.add(m.group(1));
        }
        List<String[]> scoped = new ArrayList<>();
        for (String[] d : customDecls) {
            String t = types != null ? types.getOrDefault(d[1], d[0]) : d[0];
            String expr = IrisUniformLayout.customUniformExpr(t, slots.get(d[1]));
            if (!declared.contains(d[1])) out.append("#define ").append(d[1]).append(' ').append(expr).append('\n');
            else { scoped.add(new String[]{t, d[1], expr}); out.append(t).append(' ').append(d[1]).append(";\n"); }
        }
        if (scoped.isEmpty()) return;
        out.append("void _dx12_initCustomUniforms() {\n");
        for (String[] d : scoped) out.append("    ").append(d[1]).append(" = ").append(d[2]).append(";\n");
        out.append("}\n");
        for (int i = 0; i < bodyLines.size(); i++) {
            if (!MAIN_SIG.matcher(bodyLines.get(i)).find()) continue;
            for (int j = i; j < bodyLines.size() && j <= i + 4; j++) {
                String n = bodyLines.get(j);
                int ob = n.indexOf('{');
                if (ob >= 0) { bodyLines.set(j, n.substring(0, ob + 1) + " _dx12_initCustomUniforms(); " + n.substring(ob + 1)); break; }
            }
        }
    }

    private IrisGlslPostFix() {
    }

    enum BranchState {
        ACTIVE,
        DEAD,
        UNKNOWN
    }

    /** Updates the tri-state {@code MC_VERSION} branch stack for preprocessor directives. */
    static void updateBranchStack(String trimmed, ArrayDeque<BranchState> branchStack, int mcVersion) {
        if (trimmed.matches("^#\\s*(if|ifdef|ifndef)\\b.*")) {
            Boolean mv = evalMcVersionIf(trimmed, mcVersion);
            BranchState parent = branchStack.isEmpty() ? BranchState.ACTIVE : branchStack.peek();
            if (parent == BranchState.DEAD || Boolean.FALSE.equals(mv)) branchStack.push(BranchState.DEAD);
            else if (Boolean.TRUE.equals(mv)) branchStack.push(BranchState.ACTIVE);
            else branchStack.push(BranchState.UNKNOWN);
        } else if (trimmed.matches("^#\\s*elif\\b.*") && !branchStack.isEmpty()) {
            BranchState cur = branchStack.pop();
            BranchState parent = branchStack.isEmpty() ? BranchState.ACTIVE : branchStack.peek();
            Boolean mv = evalMcVersionIf(trimmed, mcVersion);
            if (parent == BranchState.DEAD || cur == BranchState.ACTIVE) branchStack.push(BranchState.DEAD);
            else if (Boolean.TRUE.equals(mv)) branchStack.push(BranchState.ACTIVE);
            else if (Boolean.FALSE.equals(mv)) branchStack.push(BranchState.DEAD);
            else branchStack.push(BranchState.UNKNOWN);
        } else if (trimmed.matches("^#\\s*else\\b.*") && !branchStack.isEmpty()) {
            BranchState cur = branchStack.pop();
            BranchState parent = branchStack.isEmpty() ? BranchState.ACTIVE : branchStack.peek();
            if (parent == BranchState.DEAD || cur == BranchState.ACTIVE) branchStack.push(BranchState.DEAD);
            else if (cur == BranchState.DEAD) branchStack.push(BranchState.ACTIVE);
            else branchStack.push(BranchState.UNKNOWN);
        } else if (trimmed.matches("^#\\s*endif\\b.*") && !branchStack.isEmpty()) {
            branchStack.pop();
        }
    }

    /**
     * Parses single or comma-separated {@code uniform} declarations into individual
     * {@code (type, name, arraySuffix)} entries. Returns empty list if the line is not a uniform decl.
     */
    static List<String[]> parseUniformDecl(String line) {
        Matcher m = UNIFORM_MULTI_DECL.matcher(line);
        if (!m.matches()) {
            return List.of();
        }
        String type = m.group(2);
        String rest = m.group(3);
        List<String[]> result = new ArrayList<>();
        int parenDepth = 0;
        int start = 0;
        for (int i = 0; i <= rest.length(); i++) {
            char c = i < rest.length() ? rest.charAt(i) : ',';
            if (c == '(') parenDepth++;
            else if (c == ')') parenDepth--;
            else if (c == ',' && parenDepth == 0) {
                String item = rest.substring(start, i).trim();
                start = i + 1;
                int eq = item.indexOf('=');
                if (eq >= 0) item = item.substring(0, eq).trim();
                if (item.isEmpty()) continue;
                Matcher im = SIMPLE_IDENT_ARRAY.matcher(item);
                if (!im.matches()) return List.of();
                result.add(new String[]{type, im.group(1), im.group(2) == null ? "" : im.group(2)});
            }
        }
        return result;
    }

    /** Assigns deterministic {@code layout(location = N)} (splitting comma-separated decls). */
    static String assignIoLocation(String trimmedLine, IrisGlslPreprocessor.Stage stage,
                                   Map<String, Integer> inLocs, Map<String, Integer> outLocs,
                                   int[] nextIn, int[] nextOut) {
        if (trimmedLine.startsWith("layout(") || trimmedLine.startsWith("in {") || trimmedLine.startsWith("out {")) {
            return trimmedLine;
        }
        Matcher m = IO_VAR_DECL.matcher(trimmedLine);
        if (!m.matches()) {
            return trimmedLine;
        }
        String prefix = m.group(1);
        boolean isIn = "in".equals(m.group(2));
        String type = m.group(3);
        String varsPart = m.group(4).trim();
        int stride = ioLocationStride(type);
        String[] parts = varsPart.split(",");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            String v = part.trim();
            if (v.isEmpty()) continue;
            int br = v.indexOf('[');
            String varName = br >= 0 ? v.substring(0, br).trim() : v;
            Map<String, Integer> map = isIn ? inLocs : outLocs;
            int[] next = isIn ? nextIn : nextOut;
            Integer existing = map.get(varName);
            int loc;
            if (existing != null) {
                loc = existing;
            } else {
                loc = next[0];
                map.put(varName, loc);
                next[0] += stride;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append("layout(location = ").append(loc).append(") ").append(prefix).append(v).append(';');
        }
        return sb.length() == 0 ? trimmedLine : sb.toString();
    }

    /** Returns conservative SPIR-V location slot count for a varying type. */
    private static int ioLocationStride(String glslType) {
        return switch (glslType) {
            case "float", "int", "uint", "bool", "vec2", "ivec2", "uvec2", "vec3", "ivec3", "uvec3",
                 "vec4", "ivec4", "uvec4" -> 1;
            case "mat2" -> 2;
            case "mat3" -> 3;
            case "mat4" -> 4;
            default -> 16; // user-defined struct varying (can hold many fields)
        };
    }

    /** Evaluates simple {@code #if MC_VERSION <op> N} directives against {@code mcVersion}. */
    static Boolean evalMcVersionIf(String trimmedLine, int mcVersion) {
        Matcher m = MC_VERSION_IF.matcher(trimmedLine);
        if (!m.matches()) {
            return null;
        }
        int rhs = Integer.parseInt(m.group(2));
        return switch (m.group(1)) {
            case ">=" -> mcVersion >= rhs;
            case "<=" -> mcVersion <= rhs;
            case ">" -> mcVersion > rhs;
            case "<" -> mcVersion < rhs;
            case "==" -> mcVersion == rhs;
            case "!=" -> mcVersion != rhs;
            default -> null;
        };
    }

    /**
     * Converts {@code bool} uniform field types to {@code int} for Vulkan {@code std140} compliance.
     */
    static String std140SafeType(String glslType) {
        return "bool".equals(glslType) ? "int" : glslType;
    }

    static Map<String, Integer> newLocationMap() {
        return new LinkedHashMap<>();
    }

    /**
     * Renames local/parameter variables named {@code texture} to {@code _dx12_var_texture}
     * without touching {@code texture(...)} function calls (fixes BSL {@code gbuffers_terrain.fsh}).
     */
    static void renameLocalTextureVar(List<String> lines) {
        boolean found = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("//") && !trimmed.startsWith("#")
                && LOCAL_TEXTURE_DECL.matcher(line).find()) {
                found = true;
                break;
            }
        }
        if (!found) return;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.trim();
            if (!trimmed.startsWith("//") && !trimmed.startsWith("#") && line.contains("texture")) {
                lines.set(i, TEXTURE_VAR_REF.matcher(line).replaceAll("_dx12_var_texture"));
            }
        }
    }

    /**
     * Rewrites implicit-gradient {@code .Sample(s, uv)} and {@code .SampleCmp(s, uv, cmp)} calls
     * inside HLSL {@code for}/{@code while} loops to explicit-LOD {@code .SampleLevel(..., 0.0f)} /
     * {@code .SampleCmpLevelZero(...)} so {@code fxc.exe} does not fail with {@code X3511}/{@code X3570}.
     */
    static String fixHlslLoopSampling(String hlsl) {
        if (hlsl == null || (!hlsl.contains(".Sample(") && !hlsl.contains(".SampleCmp("))) {
            return hlsl == null ? "" : hlsl;
        }
        String[] lines = hlsl.split("\n", -1);
        int braceDepth = 0;
        ArrayDeque<Integer> loopEntryDepths = new ArrayDeque<>();
        boolean pendingLoopBrace = false;
        StringBuilder out = new StringBuilder(hlsl.length() + 128);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            boolean startsLoop = (trimmed.startsWith("for (") || trimmed.startsWith("for(")
                || trimmed.startsWith("while (") || trimmed.startsWith("while("))
                && !trimmed.endsWith(";");
            if (!loopEntryDepths.isEmpty()) {
                line = rewriteLoopSampleCalls(line);
            }
            for (int c = 0; c < line.length(); c++) {
                char ch = line.charAt(c);
                if (ch == '{') {
                    braceDepth++;
                    if (startsLoop || pendingLoopBrace) {
                        loopEntryDepths.push(braceDepth);
                        startsLoop = false;
                        pendingLoopBrace = false;
                    }
                } else if (ch == '}') {
                    if (!loopEntryDepths.isEmpty() && loopEntryDepths.peek() == braceDepth) {
                        loopEntryDepths.pop();
                    }
                    if (braceDepth > 0) {
                        braceDepth--;
                    }
                }
            }
            if (startsLoop) {
                pendingLoopBrace = true;
            }
            out.append(line);
            if (i < lines.length - 1) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    private static String rewriteLoopSampleCalls(String line) {
        line = rewriteMethodToLod(line, ".Sample(", ".SampleLevel(", true);
        line = rewriteMethodToLod(line, ".SampleCmp(", ".SampleCmpLevelZero(", false);
        return line;
    }

    private static String rewriteMethodToLod(String line, String needle, String replacement, boolean appendZeroLod) {
        int idx = line.indexOf(needle);
        if (idx < 0) return line;
        StringBuilder sb = new StringBuilder(line.length() + 16);
        int cursor = 0;
        while (idx >= 0) {
            int openParen = idx + needle.length() - 1;
            int closeParen = findMatchingParen(line, openParen);
            if (closeParen < 0) break;
            sb.append(line, cursor, idx).append(replacement);
            String args = line.substring(openParen + 1, closeParen);
            if (appendZeroLod) {
                int secondComma = findNthTopLevelComma(args, 2);
                if (secondComma >= 0) {
                    sb.append(args, 0, secondComma).append(", 0.0f").append(args, secondComma, args.length());
                } else {
                    sb.append(args).append(", 0.0f");
                }
            } else {
                sb.append(args);
            }
            sb.append(')');
            cursor = closeParen + 1;
            idx = line.indexOf(needle, cursor);
        }
        sb.append(line, cursor, line.length());
        return sb.toString();
    }

    private static int findMatchingParen(String s, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                if (--depth == 0) return i;
            }
        }
        return -1;
    }

    private static int findNthTopLevelComma(String s, int target) {
        int depth = 0;
        int count = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(' || c == '[' || c == '{') depth++;
            else if (c == ')' || c == ']' || c == '}') depth--;
            else if (c == ',' && depth == 0 && ++count == target) return i;
        }
        return -1;
    }
}
