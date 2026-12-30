package com.xgdt.dx12.shaderpack.iris;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Preprocesses Iris/OptiFine GLSL shaders (120–430 {@code compatibility}) into Vulkan-compliant
 * GLSL 450 core for shaderc.
 */
public final class IrisGlslPreprocessor {
    public static final int MAX_INCLUDE_DEPTH = IrisGlslIncludes.MAX_INCLUDE_DEPTH;
    public static final int MAX_EXPANDED_CHARS = IrisGlslIncludes.MAX_EXPANDED_CHARS;

    private static final Pattern VERSION_LINE = Pattern.compile("^\\s*#\\s*version\\b.*$");
    private static final Pattern FRAG_DATA_REF = Pattern.compile("\\bgl_FragData\\s*\\[\\s*(\\d+)\\s*]");
    private static final Pattern SAFE_DEFINE_KEY = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern FRAG_COLOR_REF = Pattern.compile("\\bgl_FragColor\\b");

    private IrisGlslPreprocessor() {
    }

    public enum Stage {
        VERTEX,
        FRAGMENT,
        COMPUTE
    }

    public record PreprocessResult(
        String source, List<Integer> drawBuffers, List<String> samplers,
        List<String> uniforms, List<String> warnings,
        Map<String, Integer> varyingLocations, int nextVaryingLocation,
        Map<Integer, String> inAttrRoles
    ) {
        public PreprocessResult(String source, List<Integer> drawBuffers, List<String> samplers,
                                List<String> uniforms, List<String> warnings) {
            this(source, drawBuffers, samplers, uniforms, warnings, Map.of(), 0, Map.of());
        }
        public PreprocessResult(String source, List<Integer> drawBuffers, List<String> samplers,
                                List<String> uniforms, List<String> warnings,
                                Map<String, Integer> varyingLocations, int nextVaryingLocation) {
            this(source, drawBuffers, samplers, uniforms, warnings, varyingLocations, nextVaryingLocation, Map.of());
        }
    }

    public static PreprocessResult preprocess(String entryPath, String source, Stage stage) {
        return preprocess(entryPath, source, stage, Map.of(), path -> null);
    }

    public static PreprocessResult preprocess(String entryPath, String source, Stage stage,
                                              Map<String, String> options, Function<String, String> includeReader) {
        return preprocess(entryPath, source, stage, options, includeReader, null, null);
    }

    public static PreprocessResult preprocess(String entryPath, String source, Stage stage,
                                              Map<String, String> options, Function<String, String> includeReader,
                                              Map<String, Integer> customSlots, Map<String, String> customTypes) {
        return preprocess(entryPath, source, stage, options, includeReader, customSlots, customTypes, false, null, 0);
    }

    public static PreprocessResult preprocess(String entryPath, String source, Stage stage,
                                              Map<String, String> options, Function<String, String> includeReader,
                                              Map<String, Integer> customSlots, Map<String, String> customTypes,
                                              boolean fullscreenVertex, Map<String, Integer> presetInLocs, int presetNextIn) {
        return preprocess(entryPath, source, stage, options, includeReader, customSlots, customTypes,
            fullscreenVertex, presetInLocs, presetNextIn, null, null);
    }

    public static PreprocessResult preprocess(String entryPath, String source, Stage stage,
                                              Map<String, String> options, Function<String, String> includeReader,
                                              Map<String, Integer> customSlots, Map<String, String> customTypes,
                                              boolean fullscreenVertex, Map<String, Integer> presetInLocs, int presetNextIn,
                                              Map<String, Integer> sharedSamplerBindings, int[] sharedNextBinding) {
        if (source == null) throw new IllegalArgumentException("Shader source must not be null");
        IrisGlslIncludes.ExpandedSource expanded = IrisGlslIncludes.expand(entryPath, source, includeReader);
        List<Integer> drawBuffers = parseDrawBuffers(expanded.source(), options);
        List<String> warnings = new ArrayList<>(), boundSamplers = new ArrayList<>();
        Map<String, Integer> recordedOutLocs = new LinkedHashMap<>();
        int[] recordedNextOut = {0};
        String normalized = normalizeForVulkan(expanded.source(), stage, options, warnings, customSlots, customTypes,
            boundSamplers, fullscreenVertex, presetInLocs, presetNextIn, recordedOutLocs, recordedNextOut,
            sharedSamplerBindings, sharedNextBinding);
        Map<Integer, String> inAttrRoles = stage == Stage.VERTEX
            ? IrisTextureAssetHelper.extractVsInAttrRoles(normalized) : Map.of();
        return new PreprocessResult(normalized, drawBuffers, List.copyOf(boundSamplers),
            List.copyOf(expanded.uniforms()), List.copyOf(warnings),
            Map.copyOf(recordedOutLocs), recordedNextOut[0], inAttrRoles);
    }

    private static String normalizeForVulkan(String expanded, Stage stage, Map<String, String> options,
                                             List<String> warnings, Map<String, Integer> customSlots,
                                             Map<String, String> customTypes, List<String> boundSamplers,
                                             boolean fullscreenVertex, Map<String, Integer> presetInLocs,
                                             int presetNextIn, Map<String, Integer> recordedOutLocs, int[] recordedNextOut,
                                             Map<String, Integer> sharedSamplerBindings, int[] sharedNextBinding) {
        List<String> bodyLines = new ArrayList<>();
        Map<String, UniformField> uniformFields = new LinkedHashMap<>();
        Map<String, Integer> samplerBindings = sharedSamplerBindings != null ? sharedSamplerBindings : new LinkedHashMap<>();
        int[] nextSamplerBinding = sharedNextBinding != null ? sharedNextBinding : new int[]{0};
        Set<String> boolUniforms = new LinkedHashSet<>();
        Set<String> usedBuiltinAttrs = new LinkedHashSet<>();
        Set<String> neededCompatUniforms = new LinkedHashSet<>();
        Set<Integer> fragDataIndices = new TreeSet<>();
        Map<String, Integer> inLocs = IrisGlslPostFix.newLocationMap();
        Map<String, Integer> outLocs = IrisGlslPostFix.newLocationMap();
        int[] nextIn = {stage == Stage.VERTEX ? IrisGlslCompatRewriter.FIRST_USER_VS_IN_LOC : 0};
        if (presetInLocs != null && !presetInLocs.isEmpty()) {
            inLocs.putAll(presetInLocs);
            nextIn[0] = Math.max(nextIn[0], presetNextIn);
        }
        int[] nextOut = {0};
        boolean usesFragColor = false;
        boolean usesFogFragCoord = false;
        boolean insideBlockComment = false;
        boolean inUniformBlock = false;
        int braceDepth = 0;
        int uniformBlockStartDepth = 0;
        // Track simple `#if MC_VERSION <op> N` branches with tri-state so `#else` on unknown ifs stays live.
        java.util.ArrayDeque<IrisGlslPostFix.BranchState> branchStack = new java.util.ArrayDeque<>();

        for (String rawLine : expanded.split("\n", -1)) {
            String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            String trimmed = line.trim();
            if (!insideBlockComment && (VERSION_LINE.matcher(line).matches()
                || IrisGlslCompatRewriter.isStrippedExtension(line))) {
                continue;
            }
            if (!insideBlockComment && trimmed.startsWith("#")) {
                IrisGlslPostFix.updateBranchStack(trimmed, branchStack, 260300);
            }
            boolean inDeadMcVersionBranch = !branchStack.isEmpty()
                && branchStack.peek() == IrisGlslPostFix.BranchState.DEAD;
            if (!insideBlockComment && trimmed.startsWith("uniform ") && trimmed.contains("{")) {
                inUniformBlock = true;
                uniformBlockStartDepth = braceDepth;
            }
            if (!insideBlockComment && !inUniformBlock && braceDepth == 0) {
                List<String[]> decls = IrisGlslPostFix.parseUniformDecl(line);
                if (!decls.isEmpty()) {
                    StringBuilder inlineSamplers = null;
                    if (!inDeadMcVersionBranch) {
                        for (String[] d : decls) {
                            String type = d[0];
                            String name = d[1];
                            String arr = d[2];
                            if (IrisGlslIncludes.isOpaqueType(type)) {
                                int binding = samplerBindings.computeIfAbsent(name, k -> nextSamplerBinding[0]++);
                                if (inlineSamplers == null) {
                                    inlineSamplers = new StringBuilder();
                                } else {
                                    inlineSamplers.append('\n');
                                }
                                inlineSamplers.append("layout(set = 0, binding = ").append(binding)
                                    .append(") uniform ").append(type).append(' ').append(name).append(arr).append(';');
                            } else {
                                if ("bool".equals(type)) {
                                    boolUniforms.add(name);
                                }
                                uniformFields.putIfAbsent(name,
                                    new UniformField(IrisGlslPostFix.std140SafeType(type), name, arr));
                            }
                        }
                    }
                    if (inlineSamplers != null) {
                        bodyLines.add(inlineSamplers.toString());
                    }
                    continue;
                }
            }
            if (!insideBlockComment) {
                line = IrisGlslCompatRewriter.rewriteLegacyLine(
                    line, stage, usedBuiltinAttrs, neededCompatUniforms, fullscreenVertex);
                if (line.contains("_dx12_fogFragCoord")) {
                    usesFogFragCoord = true;
                }
                String t = line.trim();
                String located = IrisGlslPostFix.assignIoLocation(
                    t, stage, inLocs, outLocs, nextIn, nextOut);
                if (!located.equals(t)) {
                    line = located;
                }
                if (stage == Stage.FRAGMENT) {
                    int lc = line.indexOf("//");
                    String code = lc >= 0 ? line.substring(0, lc) : line;
                    if (FRAG_COLOR_REF.matcher(code).find()) {
                        usesFragColor = true;
                        code = FRAG_COLOR_REF.matcher(code).replaceAll("_dx12_fragColor");
                    }
                    Matcher fdm = FRAG_DATA_REF.matcher(code);
                    if (fdm.find()) {
                        StringBuffer sb = new StringBuffer();
                        do {
                            int idx = Integer.parseInt(fdm.group(1));
                            fragDataIndices.add(idx);
                            fdm.appendReplacement(sb, "_dx12_fragData" + idx);
                        } while (fdm.find());
                        fdm.appendTail(sb);
                        code = sb.toString();
                    }
                    line = lc >= 0 ? code + line.substring(lc) : code;
                }
            }
            braceDepth += countDelta(line, '{', '}');
            if (inUniformBlock && braceDepth <= uniformBlockStartDepth) {
                inUniformBlock = false;
            }
            insideBlockComment = updateBlockComment(line, insideBlockComment);
            bodyLines.add(line);
        }
        IrisGlslPostFix.renameLocalTextureVar(bodyLines);
        boundSamplers.addAll(samplerBindings.keySet());
        if (stage == Stage.VERTEX) {
            recordedOutLocs.putAll(outLocs);
            recordedNextOut[0] = nextOut[0];
        }
        return assembleOutput(bodyLines, uniformFields, neededCompatUniforms, boolUniforms,
            stage, options, usesFragColor, usesFogFragCoord, fragDataIndices, usedBuiltinAttrs,
            warnings, customSlots, customTypes, fullscreenVertex);
    }

    private static String assembleOutput(List<String> bodyLines, Map<String, UniformField> uniformFields,
                                         Set<String> neededCompatUniforms, Set<String> boolUniforms,
                                         Stage stage, Map<String, String> options,
                                         boolean usesFragColor, boolean usesFogFragCoord,
                                         Set<Integer> fragDataIndices, Set<String> usedBuiltinAttrs,
                                         List<String> warnings, Map<String, Integer> customSlots,
                                         Map<String, String> customTypes, boolean fullscreenVertex) {
        StringBuilder out = new StringBuilder(bodyLines.size() * 48 + 1024);
        out.append("#version 450 core\n");
        appendDefines(out, options);
        if (customSlots != null) {
            List<String[]> declared = new ArrayList<>(uniformFields.size()), customDecls = new ArrayList<>();
            for (UniformField f : uniformFields.values()) {
                String t = boolUniforms.contains(f.name()) ? "bool" : f.type();
                Integer slot = customSlots.get(f.name());
                if (!IrisUniformLayout.isKnownBuiltin(f.name()) && slot != null && slot >= 0 && slot < IrisUniformLayout.CUSTOM_UNIFORM_SLOTS && f.array().isEmpty()) {
                    customDecls.add(new String[]{t, f.name(), f.array()});
                } else declared.add(new String[]{t, f.name(), f.array()});
            }
            IrisUniformLayout.appendCanonicalDecls(out, declared, neededCompatUniforms, null, customTypes);
            IrisGlslPostFix.emitScopedCustomUniforms(out, bodyLines, customDecls, customSlots, customTypes);
        } else if (!uniformFields.isEmpty() || !neededCompatUniforms.isEmpty()) {
            out.append("layout(std140, set = 0, binding = 0) uniform IrisUniforms {\n");
            for (UniformField f : uniformFields.values()) {
                String fieldName = boolUniforms.contains(f.name()) ? ("_dx12_b_" + f.name()) : f.name();
                out.append("    ").append(f.type()).append(' ').append(fieldName).append(f.array()).append(";\n");
            }
            for (String compat : neededCompatUniforms) {
                out.append("    ").append(compat).append(";\n");
            }
            out.append("};\n");
            for (String b : boolUniforms) {
                out.append("const bool _dx12_unused_").append(b).append(" = false;\n");
                out.append("#define ").append(b).append(" (_dx12_b_").append(b).append(" != 0)\n");
            }
        }
        if (usesFogFragCoord) {
            out.append("float _dx12_fogFragCoord = 0.0;\n");
        }
        if (stage == Stage.FRAGMENT) {
            if (usesFragColor) {
                out.append("layout(location = 0) out vec4 _dx12_fragColor;\n");
            }
            for (int idx : fragDataIndices) {
                out.append("layout(location = ").append(idx).append(") out vec4 _dx12_fragData").append(idx).append(";\n");
            }
            if (usesFragColor && fragDataIndices.contains(0)) {
                warnings.add("Shader writes both gl_FragColor and gl_FragData[0]; location 0 conflicts.");
            }
        } else if (stage == Stage.VERTEX) {
            if (fullscreenVertex) out.append(IrisGlslCompatRewriter.FULLSCREEN_VS_PRELUDE);
            else for (String attr : usedBuiltinAttrs) {
                String decl = IrisGlslCompatRewriter.BUILTIN_VS_ATTRS.get(attr);
                if (decl != null) out.append(decl).append('\n');
            }
        }
        for (String bodyLine : bodyLines) {
            out.append(bodyLine).append('\n');
        }
        return out.toString();
    }

    private static void appendDefines(StringBuilder out, Map<String, String> options) {
        out.append("#define IS_IRIS 1\n#define IS_OPTIFINE 1\n#define MC_VERSION 260300\n#define MC_OS_WINDOWS 1\n");
        out.append("#define MC_GL_VERSION 450\n#define MC_GLSL_VERSION 450\n#define MC_RENDER_QUALITY 1.0\n#define MC_SHADOW_QUALITY 1.0\n");
        out.append("#define MC_HAND_DEPTH 0.125\n#define MC_NORMAL_MAP 0\n#define MC_SPECULAR_MAP 0\n#define MC_OLD_HAND_LIGHT 0\n");
        out.append("#define MC_OLD_LIGHTING 0\n#define DX12_IRIS_BRIDGE 1\n").append(IrisGlslCompatRewriter.RENDER_STAGE_DEFINES);
        if (options == null || options.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> e : options.entrySet()) {
            String key = e.getKey() == null ? "" : e.getKey().trim();
            if (key.startsWith("option.")) {
                key = key.substring("option.".length());
            }
            if (!SAFE_DEFINE_KEY.matcher(key).matches() || IrisUniformLayout.isKnownBuiltin(key)) continue;
            if (isNonOptionPropertyKey(key)) continue;
            String val = e.getValue() == null ? "1" : e.getValue().trim();
            if ("true".equalsIgnoreCase(val)) out.append("#define ").append(key).append(" 1\n");
            else if ("false".equalsIgnoreCase(val)) out.append("#define ").append(key).append(" 0\n");
            else if (isSafeDefineValue(val)) out.append("#define ").append(key).append(' ').append(val).append('\n');
        }
    }
    private static boolean isNonOptionPropertyKey(String k) {
        return "screen".equals(k) || "sliders".equals(k) || "clouds".equals(k) || "dhClouds".equals(k)
            || "name".equals(k) || "description".equals(k) || "author".equals(k) || "version".equals(k) || "vignette".equals(k);
    }
    private static boolean isSafeDefineValue(String v) {
        return !v.isEmpty() && v.indexOf('\n') < 0 && v.indexOf('\\') < 0 && v.indexOf('=') < 0
            && v.indexOf(';') < 0 && v.indexOf('{') < 0 && v.indexOf('}') < 0 && v.indexOf('<') < 0 && v.indexOf('>') < 0;
    }

    public static List<Integer> parseDrawBuffers(String source) {
        return IrisGlslCompatRewriter.parseDrawBuffers(source, Map.of());
    }

    public static List<Integer> parseDrawBuffers(String source, Map<String, String> options) {
        return IrisGlslCompatRewriter.parseDrawBuffers(source, options);
    }

    private static int countDelta(String line, char open, char close) {
        int d = 0;
        for (int i = 0; i < line.length(); i++) { char c = line.charAt(i); if (c == open) d++; else if (c == close) d--; }
        return d;
    }

    private static boolean updateBlockComment(String line, boolean in) {
        for (int i = 0; i + 1 < line.length(); i++) {
            char a = line.charAt(i), b = line.charAt(i + 1);
            if (!in && a == '/' && b == '/') break;
            if (!in && a == '/' && b == '*') { in = true; i++; }
            else if (in && a == '*' && b == '/') { in = false; i++; }
        }
        return in;
    }

    private record UniformField(String type, String name, String array) {}
}
