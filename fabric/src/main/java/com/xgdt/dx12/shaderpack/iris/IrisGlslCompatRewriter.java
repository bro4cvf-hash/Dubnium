package com.xgdt.dx12.shaderpack.iris;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Legacy GLSL 120–430 {@code compatibility} to Vulkan GLSL 450 core line/expression rewriter.
 * Kept separate from {@link IrisGlslPreprocessor} so both files stay small and focused.
 */
final class IrisGlslCompatRewriter {
    private static final Pattern LEGACY_EXTENSION = Pattern.compile("^\\s*#\\s*extension\\s+(GL_ARB_shader_texture_lod|GL_ARB_explicit_attrib_location|GL_EXT_gpu_shader4|GL_ARB_draw_buffers|GL_ARB_shader_bit_encoding|GL_ARB_gpu_shader5|GL_ARB_shading_language_420pack|GL_ARB_texture_gather|GL_EXT_texture_array|GL_ARB_derivative_control|GL_ARB_texture_query_lod|GL_ARB_conservative_depth|GL_ARB_uniform_buffer_object|GL_ARB_separate_shader_objects|GL_OES_\\w+|GL_NV_\\w+)\\b.*$");

    private static final Pattern LEGACY_ATTRIBUTE = Pattern.compile("^(\\s*)attribute\\s+");
    private static final Pattern LEGACY_VARYING = Pattern.compile("^(\\s*)((?:(?:flat|noperspective|smooth|centroid)\\s+)*)varying\\s+");
    private static final Pattern TEX2D_LOD = Pattern.compile("\\btexture2DLod(?:ARB)?\\s*\\("), TEX2D_GRAD = Pattern.compile("\\btexture2DGrad(?:ARB)?\\s*\\(");
    private static final Pattern TEX2D_PROJ = Pattern.compile("\\btexture2DProj(?:ARB)?\\s*\\("), TEX2D = Pattern.compile("\\btexture2D\\s*\\(");
    private static final Pattern TEX3D_LOD = Pattern.compile("\\btexture3DLod(?:ARB)?\\s*\\("), TEX3D = Pattern.compile("\\btexture3D\\s*\\(");
    private static final Pattern TEXCUBE_LOD = Pattern.compile("\\btextureCubeLod(?:ARB)?\\s*\\("), TEXCUBE = Pattern.compile("\\btextureCube\\s*\\(");
    private static final Pattern SHADOW2D_LOD = Pattern.compile("\\bshadow2DLod\\s*\\("), SHADOW2D = Pattern.compile("\\bshadow2D\\s*\\(");
    private static final Pattern GL_MODELVIEW = Pattern.compile("\\bgl_ModelViewMatrix\\b"), GL_PROJECTION = Pattern.compile("\\bgl_ProjectionMatrix\\b");
    private static final Pattern GL_MVP = Pattern.compile("\\bgl_ModelViewProjectionMatrix\\b"), GL_NORMAL_MATRIX = Pattern.compile("\\bgl_NormalMatrix\\b");
    private static final Pattern GL_MODELVIEW_INV = Pattern.compile("\\bgl_ModelViewMatrixInverse\\b"), GL_PROJECTION_INV = Pattern.compile("\\bgl_ProjectionMatrixInverse\\b");
    private static final Pattern GL_TEX_MATRIX_0 = Pattern.compile("\\bgl_TextureMatrix\\s*\\[\\s*0\\s*]"), GL_TEX_MATRIX_1 = Pattern.compile("\\bgl_TextureMatrix\\s*\\[\\s*1\\s*]");
    private static final Pattern GL_TEX_MATRIX_2 = Pattern.compile("\\bgl_TextureMatrix\\s*\\[\\s*2\\s*]"), GL_TEX_MATRIX_INV_0 = Pattern.compile("\\bgl_TextureMatrixInverse\\s*\\[\\s*0\\s*]");
    private static final Pattern GL_TEX_MATRIX_INV_1 = Pattern.compile("\\bgl_TextureMatrixInverse\\s*\\[\\s*1\\s*]");
    private static final Pattern GL_VERTEX = Pattern.compile("\\bgl_Vertex\\b"), GL_COLOR = Pattern.compile("\\bgl_Color\\b"), GL_NORMAL = Pattern.compile("\\bgl_Normal\\b");
    private static final Pattern GL_TEXCOORD0 = Pattern.compile("\\bgl_MultiTexCoord0\\b"), GL_TEXCOORD1 = Pattern.compile("\\bgl_MultiTexCoord1\\b"), GL_TEXCOORD2 = Pattern.compile("\\bgl_MultiTexCoord2\\b");
    private static final Pattern FTRANSFORM = Pattern.compile("\\bftransform\\s*\\(\\s*\\)"), RESERVED_SAMPLER_IDENT = Pattern.compile("\\bsampler\\b");
    private static final Pattern GL_FOG_COLOR = Pattern.compile("\\bgl_Fog\\.color\\b"), GL_FOG_START = Pattern.compile("\\bgl_Fog\\.start\\b"), GL_FOG_END = Pattern.compile("\\bgl_Fog\\.end\\b");
    private static final Pattern GL_FOG_DENSITY = Pattern.compile("\\bgl_Fog\\.density\\b"), GL_FOG_SCALE = Pattern.compile("\\bgl_Fog\\.scale\\b"), GL_FOG_FRAG_COORD = Pattern.compile("\\bgl_FogFragCoord\\b");
    private static final Pattern VA_POSITION = Pattern.compile("\\bvaPosition\\b"), VA_UV0 = Pattern.compile("\\bvaUV0\\b"), VA_NORMAL = Pattern.compile("\\bvaNormal\\b");
    private static final Pattern GL_VERTEX_ID = Pattern.compile("\\bgl_VertexID\\b"), CORE_PROJ_MATRIX = Pattern.compile("\\bprojectionMatrix\\b"), CORE_MV_MATRIX = Pattern.compile("\\bmodelViewMatrix\\b");
    private static final Pattern VERTEX_STRIP_ATTR_DECL = Pattern.compile(
        "^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?(?:in|attribute)\\s+(?:int\\s+blockEntityId|vec3\\s+(?:vaPosition|vaNormal))\\s*;\\s*(?://.*)?$");
    static final String RENDER_STAGE_DEFINES =
        "#define MC_RENDER_STAGE_NONE 0\n#define MC_RENDER_STAGE_SKY 1\n#define MC_RENDER_STAGE_SUNSET 2\n#define MC_RENDER_STAGE_CUSTOM_SKY 3\n#define MC_RENDER_STAGE_SUN 4\n#define MC_RENDER_STAGE_MOON 5\n"
            + "#define MC_RENDER_STAGE_STARS 6\n#define MC_RENDER_STAGE_VOID 7\n#define MC_RENDER_STAGE_TERRAIN_SOLID 8\n#define MC_RENDER_STAGE_TERRAIN_CUTOUT_MIPPED 9\n#define MC_RENDER_STAGE_TERRAIN_CUTOUT 10\n#define MC_RENDER_STAGE_ENTITIES 11\n"
            + "#define MC_RENDER_STAGE_BLOCK_ENTITIES 12\n#define MC_RENDER_STAGE_DESTROY 13\n#define MC_RENDER_STAGE_OUTLINE 14\n#define MC_RENDER_STAGE_DEBUG 15\n#define MC_RENDER_STAGE_HAND_SOLID 16\n#define MC_RENDER_STAGE_TERRAIN_TRANSLUCENT 17\n"
            + "#define MC_RENDER_STAGE_TRIPWIRE 18\n#define MC_RENDER_STAGE_PARTICLES 19\n#define MC_RENDER_STAGE_CLOUDS 20\n#define MC_RENDER_STAGE_RAIN_SNOW 21\n#define MC_RENDER_STAGE_WORLD_BORDER 22\n#define MC_RENDER_STAGE_HAND_TRANSLUCENT 23\n";
    private static final Pattern FULLSCREEN_ATTR_DECL = Pattern.compile(
        "^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?(?:in|attribute)\\s+\\w+\\s+(?:vaPosition|vaUV0|vaColor|vaNormal)\\s*;\\s*(?://.*)?$");
    private static final Pattern DRAWBUFFERS_DIRECTIVE = Pattern.compile("/\\*\\s*DRAWBUFFERS\\s*:\\s*([0-9]+)\\s*\\*/");
    private static final Pattern RENDERTARGETS_DIRECTIVE = Pattern.compile("/\\*\\s*RENDERTARGETS\\s*:\\s*([0-9,\\s]+)\\s*\\*/");
    private static final Pattern DEFINE_DIR = Pattern.compile("^#\\s*define\\s+([A-Za-z_][A-Za-z0-9_]*)(?:\\s+(.*))?$");
    private static final Pattern UNDEF_DIR = Pattern.compile("^#\\s*undef\\s+([A-Za-z_][A-Za-z0-9_]*)\\b.*");
    private static final Pattern IF_DIR = Pattern.compile("^#\\s*(if|ifdef|ifndef|elif)\\s+(.*)$");

    private static final String TEX_MATRIX_1 =
        "mat4(0.00390625, 0.0, 0.0, 0.0, 0.0, 0.00390625, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.03125, 0.03125, 0.0, 1.0)";
    private static final String TEX_MATRIX_INV_1 =
        "mat4(256.0, 0.0, 0.0, 0.0, 0.0, 256.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, -8.0, -8.0, 0.0, 1.0)";
    static final String FULLSCREEN_ORTHO_MATRIX =
        "mat4(2.0, 0.0, 0.0, 0.0, 0.0, 2.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, -1.0, -1.0, 0.0, 1.0)";
    static final String FULLSCREEN_ORTHO_INV =
        "mat4(0.5, 0.0, 0.0, 0.0, 0.0, 0.5, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.5, 0.5, 0.0, 1.0)";
    static final String FULLSCREEN_VS_PRELUDE = """
        vec2 _dx12_fsUvFn() { return vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2); }
        #define _dx12_fsUv (_dx12_fsUvFn())
        #define _dx12_glVertex vec4(_dx12_fsUv.x, _dx12_fsUv.y, 0.0, 1.0)
        #define _dx12_glTexCoord0 vec4(_dx12_fsUv.x, _dx12_fsUv.y, 0.0, 1.0)
        #define _dx12_ftransform vec4(_dx12_fsUv.x * 2.0 - 1.0, _dx12_fsUv.y * 2.0 - 1.0, 0.0, 1.0)
        """;

    /** Fixed vertex attribute slots so VS matches DirectXmod/Iris conventions cleanly. */
    static final Map<String, String> BUILTIN_VS_ATTRS = Map.of(
        "_dx12_vertex", "layout(location = 0) in vec4 _dx12_vertex;", "_dx12_texCoord0", "layout(location = 1) in vec4 _dx12_texCoord0;",
        "_dx12_texCoord1", "layout(location = 2) in vec4 _dx12_texCoord1;", "_dx12_texCoord2", "layout(location = 3) in vec4 _dx12_texCoord2;",
        "_dx12_color", "layout(location = 4) in vec4 _dx12_color;", "_dx12_normal", "layout(location = 5) in vec3 _dx12_normal;");
    static final int FIRST_USER_VS_IN_LOC = 8;

    private IrisGlslCompatRewriter() {}

    static boolean isStrippedExtension(String line) { return LEGACY_EXTENSION.matcher(line).matches(); }

    static String rewriteLegacyLine(String line, IrisGlslPreprocessor.Stage stage, Set<String> usedBuiltinAttrs, Set<String> neededCompatUniforms) {
        return rewriteLegacyLine(line, stage, usedBuiltinAttrs, neededCompatUniforms, false);
    }

    static String rewriteLegacyLine(String line, IrisGlslPreprocessor.Stage stage, Set<String> usedBuiltinAttrs, Set<String> neededCompatUniforms, boolean fullscreenVertex) {
        if (stage == IrisGlslPreprocessor.Stage.VERTEX) {
            if (VERTEX_STRIP_ATTR_DECL.matcher(line).matches()) return "";
            if (fullscreenVertex && FULLSCREEN_ATTR_DECL.matcher(line).matches()) return "";
            line = LEGACY_ATTRIBUTE.matcher(line).replaceFirst("$1in ");
            line = LEGACY_VARYING.matcher(line).replaceFirst("$1$2out ");
            line = GL_VERTEX_ID.matcher(line).replaceAll("gl_VertexIndex");
        } else if (stage == IrisGlslPreprocessor.Stage.FRAGMENT) {
            line = LEGACY_VARYING.matcher(line).replaceFirst("$1$2in ");
        }
        line = rewriteTextureCalls(line);
        line = rewriteLegacyMatrices(line, neededCompatUniforms, fullscreenVertex && stage == IrisGlslPreprocessor.Stage.VERTEX);
        line = rewriteLegacyFog(line, neededCompatUniforms);
        if (stage == IrisGlslPreprocessor.Stage.VERTEX) {
            line = rewriteVertexBuiltins(line, usedBuiltinAttrs, fullscreenVertex);
        }
        return line;
    }

    private static String rewriteTextureCalls(String line) {
        line = TEX2D_LOD.matcher(line).replaceAll("textureLod(");
        line = TEX2D_GRAD.matcher(line).replaceAll("textureGrad(");
        line = TEX2D_PROJ.matcher(line).replaceAll("textureProj(");
        line = TEX2D.matcher(line).replaceAll("texture(");
        line = TEX3D_LOD.matcher(line).replaceAll("textureLod(");
        line = TEX3D.matcher(line).replaceAll("texture(");
        line = TEXCUBE_LOD.matcher(line).replaceAll("textureLod(");
        line = TEXCUBE.matcher(line).replaceAll("texture(");
        line = wrapShadowCall(line, SHADOW2D_LOD, "textureLod");
        line = wrapShadowCall(line, SHADOW2D, "texture");
        return line;
    }

    static String wrapShadowCall(String line, Pattern pattern, String replacementFn) {
        Matcher m = pattern.matcher(line);
        if (!m.find()) return line;
        StringBuilder out = new StringBuilder(line.length() + 16);
        int cursor = 0;
        do {
            int openParen = m.end() - 1, closeParen = findMatchingParen(line, openParen);
            if (closeParen < 0) break;
            out.append(line, cursor, m.start()).append("vec4(").append(replacementFn).append(line, openParen, closeParen + 1).append(')');
            cursor = closeParen + 1;
        } while (m.find(cursor));
        return out.append(line, cursor, line.length()).toString();
    }

    private static int findMatchingParen(String s, int openIdx) {
        for (int i = openIdx, depth = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
        }
        return -1;
    }

    private static String rewriteLegacyMatrices(String line, Set<String> neededCompatUniforms, boolean fullscreenVs) {
        if (fullscreenVs) {
            line = GL_MODELVIEW_INV.matcher(line).replaceAll("mat4(1.0)");
            line = GL_PROJECTION_INV.matcher(line).replaceAll(FULLSCREEN_ORTHO_INV);
            line = GL_MVP.matcher(line).replaceAll(FULLSCREEN_ORTHO_MATRIX);
            line = GL_MODELVIEW.matcher(line).replaceAll("mat4(1.0)");
            line = GL_PROJECTION.matcher(line).replaceAll(FULLSCREEN_ORTHO_MATRIX);
            line = GL_NORMAL_MATRIX.matcher(line).replaceAll("mat3(1.0)");
        } else {
            if (GL_MODELVIEW_INV.matcher(line).find()) { neededCompatUniforms.add("mat4 _dx12_modelViewInverse"); line = GL_MODELVIEW_INV.matcher(line).replaceAll("_dx12_modelViewInverse"); }
            if (GL_PROJECTION_INV.matcher(line).find()) { neededCompatUniforms.add("mat4 _dx12_projectionInverse"); line = GL_PROJECTION_INV.matcher(line).replaceAll("_dx12_projectionInverse"); }
            if (GL_MVP.matcher(line).find()) { neededCompatUniforms.add("mat4 _dx12_projection"); neededCompatUniforms.add("mat4 _dx12_modelView"); line = GL_MVP.matcher(line).replaceAll("(_dx12_projection * _dx12_modelView)"); }
            if (GL_MODELVIEW.matcher(line).find()) { neededCompatUniforms.add("mat4 _dx12_modelView"); line = GL_MODELVIEW.matcher(line).replaceAll("_dx12_modelView"); }
            if (GL_PROJECTION.matcher(line).find()) { neededCompatUniforms.add("mat4 _dx12_projection"); line = GL_PROJECTION.matcher(line).replaceAll("_dx12_projection"); }
            if (CORE_PROJ_MATRIX.matcher(line).find()) { neededCompatUniforms.add("mat4 _dx12_projection"); line = CORE_PROJ_MATRIX.matcher(line).replaceAll("_dx12_projection"); }
            if (CORE_MV_MATRIX.matcher(line).find()) { neededCompatUniforms.add("mat4 _dx12_modelView"); line = CORE_MV_MATRIX.matcher(line).replaceAll("_dx12_modelView"); }
            if (GL_NORMAL_MATRIX.matcher(line).find()) { neededCompatUniforms.add("mat3 _dx12_normalMatrix"); line = GL_NORMAL_MATRIX.matcher(line).replaceAll("_dx12_normalMatrix"); }
        }
        line = GL_TEX_MATRIX_0.matcher(line).replaceAll("mat4(1.0)");
        line = GL_TEX_MATRIX_1.matcher(line).replaceAll(TEX_MATRIX_1);
        line = GL_TEX_MATRIX_2.matcher(line).replaceAll("mat4(1.0)");
        line = GL_TEX_MATRIX_INV_0.matcher(line).replaceAll("mat4(1.0)");
        return GL_TEX_MATRIX_INV_1.matcher(line).replaceAll(TEX_MATRIX_INV_1);
    }

    private static String rewriteLegacyFog(String line, Set<String> neededCompatUniforms) {
        if (GL_FOG_COLOR.matcher(line).find()) { neededCompatUniforms.add("vec4 _dx12_fogColor"); line = GL_FOG_COLOR.matcher(line).replaceAll("_dx12_fogColor"); }
        if (GL_FOG_START.matcher(line).find()) { neededCompatUniforms.add("float _dx12_fogStart"); line = GL_FOG_START.matcher(line).replaceAll("_dx12_fogStart"); }
        if (GL_FOG_END.matcher(line).find()) { neededCompatUniforms.add("float _dx12_fogEnd"); line = GL_FOG_END.matcher(line).replaceAll("_dx12_fogEnd"); }
        if (GL_FOG_DENSITY.matcher(line).find()) { neededCompatUniforms.add("float _dx12_fogDensity"); line = GL_FOG_DENSITY.matcher(line).replaceAll("_dx12_fogDensity"); }
        if (GL_FOG_SCALE.matcher(line).find()) line = GL_FOG_SCALE.matcher(line).replaceAll("1.0");
        if (GL_FOG_FRAG_COORD.matcher(line).find()) line = GL_FOG_FRAG_COORD.matcher(line).replaceAll("_dx12_fogFragCoord");
        if (RESERVED_SAMPLER_IDENT.matcher(line).find()) line = RESERVED_SAMPLER_IDENT.matcher(line).replaceAll("_dx12_sampler_id");
        return line;
    }

    private static String rewriteVertexBuiltins(String line, Set<String> usedBuiltinAttrs, boolean fullscreenVs) {
        if (fullscreenVs) {
            line = FTRANSFORM.matcher(line).replaceAll("_dx12_ftransform");
            line = GL_VERTEX.matcher(line).replaceAll("_dx12_glVertex");
            line = GL_TEXCOORD0.matcher(line).replaceAll("_dx12_glTexCoord0");
            line = GL_TEXCOORD1.matcher(line).replaceAll("vec4(0.0)");
            line = GL_TEXCOORD2.matcher(line).replaceAll("vec4(0.0)");
            line = GL_COLOR.matcher(line).replaceAll("vec4(1.0)");
            line = GL_NORMAL.matcher(line).replaceAll("vec3(0.0, 0.0, 1.0)");
            line = VA_POSITION.matcher(line).replaceAll("_dx12_glVertex.xyz");
            return VA_UV0.matcher(line).replaceAll("_dx12_fsUv");
        }
        if (FTRANSFORM.matcher(line).find()) { usedBuiltinAttrs.add("_dx12_vertex"); line = FTRANSFORM.matcher(line).replaceAll("(gbufferProjection * (gbufferModelView * _dx12_vertex))"); }
        if (GL_VERTEX.matcher(line).find()) { usedBuiltinAttrs.add("_dx12_vertex"); line = GL_VERTEX.matcher(line).replaceAll("_dx12_vertex"); }
        if (GL_TEXCOORD0.matcher(line).find()) { usedBuiltinAttrs.add("_dx12_texCoord0"); line = GL_TEXCOORD0.matcher(line).replaceAll("_dx12_texCoord0"); }
        if (GL_TEXCOORD1.matcher(line).find()) { usedBuiltinAttrs.add("_dx12_texCoord1"); line = GL_TEXCOORD1.matcher(line).replaceAll("_dx12_texCoord1"); }
        if (GL_TEXCOORD2.matcher(line).find()) { usedBuiltinAttrs.add("_dx12_texCoord2"); line = GL_TEXCOORD2.matcher(line).replaceAll("_dx12_texCoord2"); }
        if (GL_COLOR.matcher(line).find()) { usedBuiltinAttrs.add("_dx12_color"); line = GL_COLOR.matcher(line).replaceAll("_dx12_color"); }
        if (GL_NORMAL.matcher(line).find()) { usedBuiltinAttrs.add("_dx12_normal"); line = GL_NORMAL.matcher(line).replaceAll("_dx12_normal"); }
        if (VA_POSITION.matcher(line).find()) { usedBuiltinAttrs.add("_dx12_vertex"); line = VA_POSITION.matcher(line).replaceAll("_dx12_vertex.xyz"); }
        if (VA_NORMAL.matcher(line).find()) { usedBuiltinAttrs.add("_dx12_normal"); line = VA_NORMAL.matcher(line).replaceAll("_dx12_normal"); }
        return line;
    }

    /** #if-aware parser for DRAWBUFFERS / RENDERTARGETS; last active RENDERTARGETS wins over DRAWBUFFERS. */
    static List<Integer> parseDrawBuffers(String source, Map<String, String> options) {
        if (source == null || source.isEmpty()) return List.of(0);
        Map<String, String> macros = seedMacros(options);
        Set<String> pinned = new java.util.HashSet<>(macros.keySet());
        ArrayDeque<Integer> stack = new ArrayDeque<>(); // bit0=parentActive, bit1=active, bit2=matched
        List<Integer> lastRt = null, lastDb = null;
        boolean inBlock = false;
        for (String raw : source.split("\n", -1)) {
            int state = stack.isEmpty() ? 2 : stack.peek();
            boolean active = (state & 2) != 0;
            String trim = raw.trim();
            if (!inBlock && trim.startsWith("#")) {
                String clean = stripSlashComment(trim).replaceAll("/\\*.*?\\*/", " ").trim();
                Matcher im = IF_DIR.matcher(clean);
                if (im.matches()) {
                    String kw = im.group(1), expr = im.group(2).trim();
                    if ("elif".equals(kw) && !stack.isEmpty()) {
                        int prev = stack.pop();
                        boolean parent = (prev & 1) != 0, matched = (prev & 4) != 0;
                        boolean take = parent && !matched && new CondParser(expr, macros).parseOr() != 0.0;
                        stack.push((parent ? 1 : 0) | (take ? 2 : 0) | ((matched || take) ? 4 : 0));
                    } else if (!"elif".equals(kw)) {
                        boolean cond = active && switch (kw) {
                            case "ifdef" -> macros.containsKey(firstIdent(expr));
                            case "ifndef" -> !macros.containsKey(firstIdent(expr));
                            default -> new CondParser(expr, macros).parseOr() != 0.0;
                        };
                        stack.push((active ? 1 : 0) | (cond ? 2 : 0) | (cond ? 4 : 0));
                    }
                } else if (clean.matches("^#\\s*else\\b.*") && !stack.isEmpty()) {
                    int prev = stack.pop(); boolean parent = (prev & 1) != 0, take = parent && (prev & 4) == 0;
                    stack.push((parent ? 1 : 0) | (take ? 2 : 0) | 4);
                } else if (clean.matches("^#\\s*endif\\b.*") && !stack.isEmpty()) {
                    stack.pop();
                } else if (active) {
                    Matcher dm = DEFINE_DIR.matcher(clean), um;
                    if (dm.matches()) {
                        String key = dm.group(1), val = dm.group(2) == null ? "" : dm.group(2).trim();
                        int nameEnd = clean.indexOf(key) + key.length();
                        if ((nameEnd >= clean.length() || clean.charAt(nameEnd) != '(') && !pinned.contains(key)) macros.put(key, val.isEmpty() ? "1" : val);
                    } else if ((um = UNDEF_DIR.matcher(clean)).matches()) macros.remove(um.group(1));
                }
            } else if (active && !inBlock) {
                String noSlash = stripSlashComment(raw);
                for (Matcher rt = RENDERTARGETS_DIRECTIVE.matcher(noSlash); rt.find(); ) {
                    List<Integer> parsed = new ArrayList<>();
                    for (String p : rt.group(1).split(",")) if (!p.trim().isEmpty()) parsed.add(Integer.parseInt(p.trim()));
                    if (!parsed.isEmpty()) lastRt = parsed;
                }
                for (Matcher db = DRAWBUFFERS_DIRECTIVE.matcher(noSlash); db.find(); ) {
                    String digits = db.group(1); List<Integer> parsed = new ArrayList<>(digits.length());
                    for (int i = 0; i < digits.length(); i++) parsed.add(digits.charAt(i) - '0');
                    if (!parsed.isEmpty()) lastDb = parsed;
                }
            }
            inBlock = updateBlockComment(raw, inBlock);
        }
        List<Integer> chosen = lastRt != null ? lastRt : lastDb;
        return chosen == null || chosen.isEmpty() ? List.of(0) : List.copyOf(chosen);
    }

    private static Map<String, String> seedMacros(Map<String, String> options) {
        Map<String, String> m = new HashMap<>(Map.ofEntries(
            Map.entry("IS_IRIS", "1"), Map.entry("IS_OPTIFINE", "1"), Map.entry("MC_VERSION", "260300"),
            Map.entry("MC_OS_WINDOWS", "1"), Map.entry("MC_GL_VERSION", "450"), Map.entry("MC_GLSL_VERSION", "450"),
            Map.entry("MC_RENDER_QUALITY", "1.0"), Map.entry("MC_SHADOW_QUALITY", "1.0"), Map.entry("MC_HAND_DEPTH", "0.125"),
            Map.entry("MC_NORMAL_MAP", "0"), Map.entry("MC_SPECULAR_MAP", "0"), Map.entry("MC_OLD_HAND_LIGHT", "0"),
            Map.entry("MC_OLD_LIGHTING", "0"), Map.entry("DX12_IRIS_BRIDGE", "1")));
        if (options != null) for (Map.Entry<String, String> e : options.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().trim();
            if (k.startsWith("option.")) k = k.substring(7);
            if (k.isEmpty() || IrisUniformLayout.isKnownBuiltin(k)) continue;
            String v = e.getValue() == null ? "1" : e.getValue().trim();
            m.put(k, "true".equalsIgnoreCase(v) ? "1" : "false".equalsIgnoreCase(v) ? "0" : v);
        }
        return m;
    }

    private static String stripSlashComment(String s) {
        boolean inB = false;
        for (int i = 0; i + 1 < s.length(); i++) {
            char a = s.charAt(i), b = s.charAt(i + 1);
            if (!inB && a == '/' && b == '/') return s.substring(0, i);
            if (!inB && a == '/' && b == '*') { inB = true; i++; } else if (inB && a == '*' && b == '/') { inB = false; i++; }
        }
        return s;
    }

    private static boolean updateBlockComment(String line, boolean in) {
        for (int i = 0; i + 1 < line.length(); i++) {
            char a = line.charAt(i), b = line.charAt(i + 1);
            if (!in && a == '/' && b == '/') break;
            if (!in && a == '/' && b == '*') { in = true; i++; } else if (in && a == '*' && b == '/') { in = false; i++; }
        }
        return in;
    }

    private static String firstIdent(String s) {
        Matcher m = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*").matcher(s);
        return m.find() ? m.group() : "";
    }

    private static final class CondParser {
        private final String s; private final Map<String, String> macros; private int pos;
        CondParser(String s, Map<String, String> macros) { this.s = s; this.macros = macros; }
        private void ws() { while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++; }
        private boolean match(String t) { if (s.startsWith(t, pos)) { pos += t.length(); return true; } return false; }
        private String parseIdent() { int st = pos; while (pos < s.length() && (Character.isLetterOrDigit(s.charAt(pos)) || s.charAt(pos) == '_')) pos++; return s.substring(st, pos); }
        double parseOr() { double v = parseAnd(); while (true) { ws(); if (match("||")) { double r = parseAnd(); v = (v != 0.0 || r != 0.0) ? 1.0 : 0.0; } else return v; } }
        private double parseAnd() { double v = parseCmp(); while (true) { ws(); if (match("&&")) { double r = parseCmp(); v = (v != 0.0 && r != 0.0) ? 1.0 : 0.0; } else return v; } }
        private double parseCmp() {
            double v = parseUnary(); ws();
            if (match("==")) return v == parseUnary() ? 1.0 : 0.0;
            if (match("!=")) return v != parseUnary() ? 1.0 : 0.0;
            if (match("<=")) return v <= parseUnary() ? 1.0 : 0.0;
            if (match(">=")) return v >= parseUnary() ? 1.0 : 0.0;
            if (match("<")) return v < parseUnary() ? 1.0 : 0.0;
            return match(">") ? (v > parseUnary() ? 1.0 : 0.0) : v;
        }
        private double parseUnary() {
            ws();
            if (match("!")) return parseUnary() == 0.0 ? 1.0 : 0.0;
            if (match("-")) return -parseUnary();
            if (match("+")) return parseUnary();
            if (match("(")) { double v = parseOr(); ws(); match(")"); return v; }
            if (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) return parseNum();
            if (pos < s.length() && (Character.isLetter(s.charAt(pos)) || s.charAt(pos) == '_')) {
                String id = parseIdent();
                if ("defined".equals(id)) { ws(); boolean p = match("("); ws(); String n = parseIdent(); ws(); if (p) match(")"); return macros.containsKey(n) ? 1.0 : 0.0; }
                String v = macros.get(id);
                if (v == null || v.isEmpty()) return 0.0;
                try { return Double.parseDouble(v.replaceAll("[uUlLfF]+$", "")); } catch (NumberFormatException ignored) { return new CondParser(v, macros).parseOr(); }
            }
            return 0.0;
        }
        private double parseNum() {
            int st = pos; while (pos < s.length() && (Character.isLetterOrDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
            String tok = s.substring(st, pos).replaceAll("[uUlLfF]+$", "");
            try { return tok.startsWith("0x") || tok.startsWith("0X") ? Long.parseLong(tok.substring(2), 16) : Double.parseDouble(tok); } catch (NumberFormatException ignored) { return 0.0; }
        }
    }
}
