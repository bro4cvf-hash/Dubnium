package com.xgdt.dx12.shaderpack.iris;

import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Legacy GLSL 120–430 {@code compatibility} to Vulkan GLSL 450 core line/expression rewriter.
 * Kept separate from {@link IrisGlslPreprocessor} so both files stay small and focused.
 */
final class IrisGlslCompatRewriter {
    private static final Pattern LEGACY_EXTENSION = Pattern.compile(
        "^\\s*#\\s*extension\\s+(GL_ARB_shader_texture_lod|GL_ARB_explicit_attrib_location|"
            + "GL_EXT_gpu_shader4|GL_ARB_draw_buffers|GL_ARB_shader_bit_encoding|GL_ARB_gpu_shader5|"
            + "GL_ARB_shading_language_420pack|GL_ARB_texture_gather|GL_EXT_texture_array|"
            + "GL_ARB_derivative_control|GL_ARB_texture_query_lod|GL_ARB_conservative_depth|"
            + "GL_ARB_uniform_buffer_object|GL_ARB_separate_shader_objects|GL_OES_\\w+|GL_NV_\\w+)\\b.*$");

    private static final Pattern LEGACY_ATTRIBUTE = Pattern.compile("^(\\s*)attribute\\s+");
    private static final Pattern LEGACY_VARYING = Pattern.compile(
        "^(\\s*)((?:(?:flat|noperspective|smooth|centroid)\\s+)*)varying\\s+");

    private static final Pattern TEX2D_LOD = Pattern.compile("\\btexture2DLod(?:ARB)?\\s*\\(");
    private static final Pattern TEX2D_GRAD = Pattern.compile("\\btexture2DGrad(?:ARB)?\\s*\\(");
    private static final Pattern TEX2D_PROJ = Pattern.compile("\\btexture2DProj(?:ARB)?\\s*\\(");
    private static final Pattern TEX2D = Pattern.compile("\\btexture2D\\s*\\(");
    private static final Pattern TEX3D_LOD = Pattern.compile("\\btexture3DLod(?:ARB)?\\s*\\(");
    private static final Pattern TEX3D = Pattern.compile("\\btexture3D\\s*\\(");
    private static final Pattern TEXCUBE_LOD = Pattern.compile("\\btextureCubeLod(?:ARB)?\\s*\\(");
    private static final Pattern TEXCUBE = Pattern.compile("\\btextureCube\\s*\\(");
    private static final Pattern SHADOW2D_LOD = Pattern.compile("\\bshadow2DLod\\s*\\(");
    private static final Pattern SHADOW2D = Pattern.compile("\\bshadow2D\\s*\\(");

    private static final Pattern GL_MODELVIEW = Pattern.compile("\\bgl_ModelViewMatrix\\b");
    private static final Pattern GL_PROJECTION = Pattern.compile("\\bgl_ProjectionMatrix\\b");
    private static final Pattern GL_MVP = Pattern.compile("\\bgl_ModelViewProjectionMatrix\\b");
    private static final Pattern GL_MODELVIEW_INV = Pattern.compile("\\bgl_ModelViewMatrixInverse\\b");
    private static final Pattern GL_PROJECTION_INV = Pattern.compile("\\bgl_ProjectionMatrixInverse\\b");
    private static final Pattern GL_NORMAL_MATRIX = Pattern.compile("\\bgl_NormalMatrix\\b");
    private static final Pattern GL_TEX_MATRIX_0 = Pattern.compile("\\bgl_TextureMatrix\\s*\\[\\s*0\\s*]");
    private static final Pattern GL_TEX_MATRIX_1 = Pattern.compile("\\bgl_TextureMatrix\\s*\\[\\s*1\\s*]");
    private static final Pattern GL_TEX_MATRIX_2 = Pattern.compile("\\bgl_TextureMatrix\\s*\\[\\s*2\\s*]");
    private static final Pattern GL_TEX_MATRIX_INV_0 = Pattern.compile("\\bgl_TextureMatrixInverse\\s*\\[\\s*0\\s*]");
    private static final Pattern GL_TEX_MATRIX_INV_1 = Pattern.compile("\\bgl_TextureMatrixInverse\\s*\\[\\s*1\\s*]");

    private static final Pattern GL_VERTEX = Pattern.compile("\\bgl_Vertex\\b");
    private static final Pattern GL_COLOR = Pattern.compile("\\bgl_Color\\b");
    private static final Pattern GL_NORMAL = Pattern.compile("\\bgl_Normal\\b");
    private static final Pattern GL_TEXCOORD0 = Pattern.compile("\\bgl_MultiTexCoord0\\b");
    private static final Pattern GL_TEXCOORD1 = Pattern.compile("\\bgl_MultiTexCoord1\\b");
    private static final Pattern GL_TEXCOORD2 = Pattern.compile("\\bgl_MultiTexCoord2\\b");
    private static final Pattern FTRANSFORM = Pattern.compile("\\bftransform\\s*\\(\\s*\\)");

    private static final Pattern GL_FOG_COLOR = Pattern.compile("\\bgl_Fog\\.color\\b");
    private static final Pattern GL_FOG_START = Pattern.compile("\\bgl_Fog\\.start\\b");
    private static final Pattern GL_FOG_END = Pattern.compile("\\bgl_Fog\\.end\\b");
    private static final Pattern GL_FOG_DENSITY = Pattern.compile("\\bgl_Fog\\.density\\b");
    private static final Pattern GL_FOG_SCALE = Pattern.compile("\\bgl_Fog\\.scale\\b");
    private static final Pattern GL_FOG_FRAG_COORD = Pattern.compile("\\bgl_FogFragCoord\\b");
    private static final Pattern RESERVED_SAMPLER_IDENT = Pattern.compile("\\bsampler\\b");
    private static final Pattern VA_POSITION = Pattern.compile("\\bvaPosition\\b");
    private static final Pattern VA_UV0 = Pattern.compile("\\bvaUV0\\b");
    private static final Pattern VA_NORMAL = Pattern.compile("\\bvaNormal\\b");
    private static final Pattern GL_VERTEX_ID = Pattern.compile("\\bgl_VertexID\\b");
    private static final Pattern CORE_PROJ_MATRIX = Pattern.compile("\\bprojectionMatrix\\b");
    private static final Pattern CORE_MV_MATRIX = Pattern.compile("\\bmodelViewMatrix\\b");
    private static final Pattern VERTEX_STRIP_ATTR_DECL = Pattern.compile(
        "^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?(?:in|attribute)\\s+(?:int\\s+blockEntityId|vec3\\s+(?:vaPosition|vaNormal))\\s*;\\s*(?://.*)?$");
    static final String RENDER_STAGE_DEFINES =
        "#define MC_RENDER_STAGE_NONE 0\n#define MC_RENDER_STAGE_SKY 1\n#define MC_RENDER_STAGE_SUNSET 2\n"
            + "#define MC_RENDER_STAGE_CUSTOM_SKY 3\n#define MC_RENDER_STAGE_SUN 4\n#define MC_RENDER_STAGE_MOON 5\n"
            + "#define MC_RENDER_STAGE_STARS 6\n#define MC_RENDER_STAGE_VOID 7\n#define MC_RENDER_STAGE_TERRAIN_SOLID 8\n"
            + "#define MC_RENDER_STAGE_TERRAIN_CUTOUT_MIPPED 9\n#define MC_RENDER_STAGE_TERRAIN_CUTOUT 10\n"
            + "#define MC_RENDER_STAGE_ENTITIES 11\n#define MC_RENDER_STAGE_BLOCK_ENTITIES 12\n#define MC_RENDER_STAGE_DESTROY 13\n"
            + "#define MC_RENDER_STAGE_OUTLINE 14\n#define MC_RENDER_STAGE_DEBUG 15\n#define MC_RENDER_STAGE_HAND_SOLID 16\n"
            + "#define MC_RENDER_STAGE_TERRAIN_TRANSLUCENT 17\n#define MC_RENDER_STAGE_TRIPWIRE 18\n#define MC_RENDER_STAGE_PARTICLES 19\n"
            + "#define MC_RENDER_STAGE_CLOUDS 20\n#define MC_RENDER_STAGE_RAIN_SNOW 21\n#define MC_RENDER_STAGE_WORLD_BORDER 22\n"
            + "#define MC_RENDER_STAGE_HAND_TRANSLUCENT 23\n";
    private static final Pattern FULLSCREEN_ATTR_DECL = Pattern.compile(
        "^\\s*(?:layout\\s*\\([^)]*\\)\\s*)?(?:in|attribute)\\s+\\w+\\s+(?:vaPosition|vaUV0|vaColor|vaNormal)\\s*;\\s*(?://.*)?$");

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
    static final Map<String, String> BUILTIN_VS_ATTRS = Map.ofEntries(
        Map.entry("_dx12_vertex", "layout(location = 0) in vec4 _dx12_vertex;"),
        Map.entry("_dx12_texCoord0", "layout(location = 1) in vec4 _dx12_texCoord0;"),
        Map.entry("_dx12_texCoord1", "layout(location = 2) in vec4 _dx12_texCoord1;"),
        Map.entry("_dx12_texCoord2", "layout(location = 3) in vec4 _dx12_texCoord2;"),
        Map.entry("_dx12_color", "layout(location = 4) in vec4 _dx12_color;"),
        Map.entry("_dx12_normal", "layout(location = 5) in vec3 _dx12_normal;")
    );

    static final int FIRST_USER_VS_IN_LOC = 8;

    private IrisGlslCompatRewriter() {
    }

    static boolean isStrippedExtension(String line) {
        return LEGACY_EXTENSION.matcher(line).matches();
    }

    static String rewriteLegacyLine(String line, IrisGlslPreprocessor.Stage stage,
                                    Set<String> usedBuiltinAttrs,
                                    Set<String> neededCompatUniforms) {
        return rewriteLegacyLine(line, stage, usedBuiltinAttrs, neededCompatUniforms, false);
    }

    static String rewriteLegacyLine(String line, IrisGlslPreprocessor.Stage stage,
                                    Set<String> usedBuiltinAttrs,
                                    Set<String> neededCompatUniforms,
                                    boolean fullscreenVertex) {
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

    /**
     * Wraps {@code shadow2D(s, p)} as {@code vec4(texture(s, p))} so {@code .r}, {@code .x},
     * {@code .rgb}, and {@code .a} all work identically on Vulkan GLSL 450 {@code sampler2DShadow}.
     */
    static String wrapShadowCall(String line, Pattern pattern, String replacementFn) {
        Matcher m = pattern.matcher(line);
        if (!m.find()) {
            return line;
        }
        StringBuilder out = new StringBuilder(line.length() + 16);
        int cursor = 0;
        while (true) {
            int start = m.start();
            int openParen = m.end() - 1;
            int closeParen = findMatchingParen(line, openParen);
            if (closeParen < 0) {
                break;
            }
            out.append(line, cursor, start);
            out.append("vec4(").append(replacementFn).append(line, openParen, closeParen + 1).append(')');
            cursor = closeParen + 1;
            if (!m.find(cursor)) {
                break;
            }
        }
        out.append(line, cursor, line.length());
        return out.toString();
    }

    private static int findMatchingParen(String s, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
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
            if (GL_MODELVIEW_INV.matcher(line).find()) {
                neededCompatUniforms.add("mat4 _dx12_modelViewInverse");
                line = GL_MODELVIEW_INV.matcher(line).replaceAll("_dx12_modelViewInverse");
            }
            if (GL_PROJECTION_INV.matcher(line).find()) {
                neededCompatUniforms.add("mat4 _dx12_projectionInverse");
                line = GL_PROJECTION_INV.matcher(line).replaceAll("_dx12_projectionInverse");
            }
            if (GL_MVP.matcher(line).find()) {
                neededCompatUniforms.add("mat4 _dx12_projection");
                neededCompatUniforms.add("mat4 _dx12_modelView");
                line = GL_MVP.matcher(line).replaceAll("(_dx12_projection * _dx12_modelView)");
            }
            if (GL_MODELVIEW.matcher(line).find()) {
                neededCompatUniforms.add("mat4 _dx12_modelView");
                line = GL_MODELVIEW.matcher(line).replaceAll("_dx12_modelView");
            }
            if (GL_PROJECTION.matcher(line).find()) {
                neededCompatUniforms.add("mat4 _dx12_projection");
                line = GL_PROJECTION.matcher(line).replaceAll("_dx12_projection");
            }
            if (CORE_PROJ_MATRIX.matcher(line).find()) {
                neededCompatUniforms.add("mat4 _dx12_projection");
                line = CORE_PROJ_MATRIX.matcher(line).replaceAll("_dx12_projection");
            }
            if (CORE_MV_MATRIX.matcher(line).find()) {
                neededCompatUniforms.add("mat4 _dx12_modelView");
                line = CORE_MV_MATRIX.matcher(line).replaceAll("_dx12_modelView");
            }
            if (GL_NORMAL_MATRIX.matcher(line).find()) {
                neededCompatUniforms.add("mat3 _dx12_normalMatrix");
                line = GL_NORMAL_MATRIX.matcher(line).replaceAll("_dx12_normalMatrix");
            }
        }
        line = GL_TEX_MATRIX_0.matcher(line).replaceAll("mat4(1.0)");
        line = GL_TEX_MATRIX_1.matcher(line).replaceAll(TEX_MATRIX_1);
        line = GL_TEX_MATRIX_2.matcher(line).replaceAll("mat4(1.0)");
        line = GL_TEX_MATRIX_INV_0.matcher(line).replaceAll("mat4(1.0)");
        line = GL_TEX_MATRIX_INV_1.matcher(line).replaceAll(TEX_MATRIX_INV_1);
        return line;
    }

    private static String rewriteLegacyFog(String line, Set<String> neededCompatUniforms) {
        if (GL_FOG_COLOR.matcher(line).find()) {
            neededCompatUniforms.add("vec4 _dx12_fogColor");
            line = GL_FOG_COLOR.matcher(line).replaceAll("_dx12_fogColor");
        }
        if (GL_FOG_START.matcher(line).find()) {
            neededCompatUniforms.add("float _dx12_fogStart");
            line = GL_FOG_START.matcher(line).replaceAll("_dx12_fogStart");
        }
        if (GL_FOG_END.matcher(line).find()) {
            neededCompatUniforms.add("float _dx12_fogEnd");
            line = GL_FOG_END.matcher(line).replaceAll("_dx12_fogEnd");
        }
        if (GL_FOG_DENSITY.matcher(line).find()) {
            neededCompatUniforms.add("float _dx12_fogDensity");
            line = GL_FOG_DENSITY.matcher(line).replaceAll("_dx12_fogDensity");
        }
        if (GL_FOG_SCALE.matcher(line).find()) {
            line = GL_FOG_SCALE.matcher(line).replaceAll("1.0");
        }
        if (GL_FOG_FRAG_COORD.matcher(line).find()) {
            line = GL_FOG_FRAG_COORD.matcher(line).replaceAll("_dx12_fogFragCoord");
        }
        if (RESERVED_SAMPLER_IDENT.matcher(line).find()) {
            line = RESERVED_SAMPLER_IDENT.matcher(line).replaceAll("_dx12_sampler_id");
        }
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
            line = VA_UV0.matcher(line).replaceAll("_dx12_fsUv");
            return line;
        }
        if (FTRANSFORM.matcher(line).find()) {
            usedBuiltinAttrs.add("_dx12_vertex");
            line = FTRANSFORM.matcher(line).replaceAll("vec4(_dx12_vertex.xy * 2.0 - 1.0, 0.0, 1.0)");
        }
        if (GL_VERTEX.matcher(line).find()) {
            usedBuiltinAttrs.add("_dx12_vertex");
            line = GL_VERTEX.matcher(line).replaceAll("_dx12_vertex");
        }
        if (GL_TEXCOORD0.matcher(line).find()) {
            usedBuiltinAttrs.add("_dx12_texCoord0");
            line = GL_TEXCOORD0.matcher(line).replaceAll("_dx12_texCoord0");
        }
        if (GL_TEXCOORD1.matcher(line).find()) {
            usedBuiltinAttrs.add("_dx12_texCoord1");
            line = GL_TEXCOORD1.matcher(line).replaceAll("_dx12_texCoord1");
        }
        if (GL_TEXCOORD2.matcher(line).find()) {
            usedBuiltinAttrs.add("_dx12_texCoord2");
            line = GL_TEXCOORD2.matcher(line).replaceAll("_dx12_texCoord2");
        }
        if (GL_COLOR.matcher(line).find()) {
            usedBuiltinAttrs.add("_dx12_color");
            line = GL_COLOR.matcher(line).replaceAll("_dx12_color");
        }
        if (GL_NORMAL.matcher(line).find()) {
            usedBuiltinAttrs.add("_dx12_normal");
            line = GL_NORMAL.matcher(line).replaceAll("_dx12_normal");
        }
        if (VA_POSITION.matcher(line).find()) {
            usedBuiltinAttrs.add("_dx12_vertex");
            line = VA_POSITION.matcher(line).replaceAll("_dx12_vertex.xyz");
        }
        if (VA_NORMAL.matcher(line).find()) {
            usedBuiltinAttrs.add("_dx12_normal");
            line = VA_NORMAL.matcher(line).replaceAll("_dx12_normal");
        }
        return line;
    }
}
