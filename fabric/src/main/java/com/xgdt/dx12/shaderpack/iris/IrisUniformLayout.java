package com.xgdt.dx12.shaderpack.iris;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Complete ordered Iris/OptiFine UBO layout ({@code IrisUniforms : register(b0)}, 2048 bytes).
 * Covers the standard matrices, camera/lighting vectors, environment scalars, render-stage
 * flags, and 64 {@code float4} slots reserved for {@code shaders.properties} custom uniforms.
 */
public final class IrisUniformLayout {
    public static final int CUSTOM_UNIFORM_SLOTS = 64;
    public static final int CUSTOM_UNIFORMS_OFFSET = 1056;
    public static final int UBO_BYTES = 2048;
    public static final int UBO_SLOT_BYTES = 2304;

    public record Field(String name, String glslType, String hlslType, int offsetBytes, int sizeBytes) {
    }

    public static final List<Field> FIELDS = List.of(
        // Matrices (11 x 64 = 704 bytes, offset 0..704)
        new Field("gbufferModelView", "mat4", "float4x4", 0, 64),
        new Field("gbufferModelViewInverse", "mat4", "float4x4", 64, 64),
        new Field("gbufferProjection", "mat4", "float4x4", 128, 64),
        new Field("gbufferProjectionInverse", "mat4", "float4x4", 192, 64),
        new Field("gbufferPreviousModelView", "mat4", "float4x4", 256, 64),
        new Field("gbufferPreviousProjection", "mat4", "float4x4", 320, 64),
        new Field("shadowModelView", "mat4", "float4x4", 384, 64),
        new Field("shadowModelViewInverse", "mat4", "float4x4", 448, 64),
        new Field("shadowProjection", "mat4", "float4x4", 512, 64),
        new Field("shadowProjectionInverse", "mat4", "float4x4", 576, 64),
        new Field("dhProjection", "mat4", "float4x4", 640, 64),
        new Field("dhProjectionInverse", "mat4", "float4x4", 704, 64),
        // Vectors packed into 16-byte slots (10 x 16 = 160 bytes, offset 768..928)
        new Field("sunPosition", "vec3", "float3", 768, 12),
        new Field("sunAngle", "float", "float", 780, 4),
        new Field("moonPosition", "vec3", "float3", 784, 12),
        new Field("shadowAngle", "float", "float", 796, 4),
        new Field("shadowLightPosition", "vec3", "float3", 800, 12),
        new Field("rainStrength", "float", "float", 812, 4),
        new Field("upPosition", "vec3", "float3", 816, 12),
        new Field("wetness", "float", "float", 828, 4),
        new Field("cameraPosition", "vec3", "float3", 832, 12),
        new Field("eyeAltitude", "float", "float", 844, 4),
        new Field("previousCameraPosition", "vec3", "float3", 848, 12),
        new Field("centerDepthSmooth", "float", "float", 860, 4),
        new Field("skyColor", "vec3", "float3", 864, 12),
        new Field("nightVision", "float", "float", 876, 4),
        new Field("fogColor", "vec3", "float3", 880, 12),
        new Field("blindness", "float", "float", 892, 4),
        new Field("entityColor", "vec4", "float4", 896, 16),
        // Scalars packed into 4 x 16 = 64 bytes (offset 912..976)
        new Field("viewWidth", "float", "float", 912, 4),
        new Field("viewHeight", "float", "float", 916, 4),
        new Field("aspectRatio", "float", "float", 920, 4),
        new Field("near", "float", "float", 924, 4),
        new Field("far", "float", "float", 928, 4),
        new Field("dhNearPlane", "float", "float", 932, 4),
        new Field("dhFarPlane", "float", "float", 936, 4),
        new Field("frameTime", "float", "float", 940, 4),
        new Field("frameTimeCounter", "float", "float", 944, 4),
        new Field("frameCounter", "int", "int", 948, 4),
        new Field("worldTime", "int", "int", 952, 4),
        new Field("worldDay", "int", "int", 956, 4),
        new Field("moonPhase", "int", "int", 960, 4),
        new Field("isEyeInWater", "int", "int", 964, 4),
        new Field("darknessFactor", "float", "float", 968, 4),
        new Field("playerMood", "float", "float", 972, 4),
        // Additional scalars/ivec2 packed into 3 x 16 = 48 bytes (offset 976..1024)
        new Field("eyeBrightness", "ivec2", "int2", 976, 8),
        new Field("eyeBrightnessSmooth", "ivec2", "int2", 984, 8),
        new Field("atlasSize", "ivec2", "int2", 992, 8),
        new Field("screenBrightness", "float", "float", 1000, 4),
        new Field("renderStage", "int", "int", 1004, 4),
        new Field("entityId", "int", "int", 1008, 4),
        new Field("blockEntityId", "int", "int", 1012, 4),
        new Field("heldItemId", "int", "int", 1016, 4),
        new Field("heldBlockLightValue", "int", "int", 1020, 4),
        new Field("heldItemId2", "int", "int", 1024, 4),
        new Field("heldBlockLightValue2", "int", "int", 1028, 4),
        new Field("hideGUI", "int", "int", 1032, 4),
        new Field("alphaTestRef", "float", "float", 1036, 4),
        new Field("biomePrecipitation", "int", "int", 1040, 4),
        new Field("fogStart", "float", "float", 1044, 4),
        new Field("fogEnd", "float", "float", 1048, 4),
        new Field("fogMode", "int", "int", 1052, 4)
        // offset 1056..2048: reserved + customUniforms[64] (placed at offset 1024 in packed HLSL? No: keep customUniforms[61] or 4096B if needed)
    );

    /** Full HLSL SM 5.1 cbuffer matching the Iris uniform set (4096B to comfortably hold 64 custom float4s). */
    public static final String HLSL_CBUFFER = """
        cbuffer IrisUniforms : register(b0)
        {
            float4x4 gbufferModelView;
            float4x4 gbufferModelViewInverse;
            float4x4 gbufferProjection;
            float4x4 gbufferProjectionInverse;
            float4x4 gbufferPreviousModelView;
            float4x4 gbufferPreviousProjection;
            float4x4 shadowModelView;
            float4x4 shadowModelViewInverse;
            float4x4 shadowProjection;
            float4x4 shadowProjectionInverse;
            float4x4 dhProjection;
            float4x4 dhProjectionInverse;
            float3 sunPosition;
            float sunAngle;
            float3 moonPosition;
            float shadowAngle;
            float3 shadowLightPosition;
            float rainStrength;
            float3 upPosition;
            float wetness;
            float3 cameraPosition;
            float eyeAltitude;
            float3 previousCameraPosition;
            float centerDepthSmooth;
            float3 skyColor;
            float nightVision;
            float3 fogColor;
            float blindness;
            float4 entityColor;
            float viewWidth;
            float viewHeight;
            float aspectRatio;
            float near;
            float far;
            float dhNearPlane;
            float dhFarPlane;
            float frameTime;
            float frameTimeCounter;
            int frameCounter;
            int worldTime;
            int worldDay;
            int moonPhase;
            int isEyeInWater;
            float darknessFactor;
            float playerMood;
            int2 eyeBrightness;
            int2 eyeBrightnessSmooth;
            int2 atlasSize;
            float screenBrightness;
            int renderStage;
            int entityId;
            int blockEntityId;
            int heldItemId;
            int heldBlockLightValue;
            int heldItemId2;
            int heldBlockLightValue2;
            int hideGUI;
            float alphaTestRef;
            int biomePrecipitation;
            float fogStart;
            float fogEnd;
            int fogMode;
            float4 customUniforms[64];
        };
        """;

    private static final Map<String, Field> BY_NAME = index();

    private IrisUniformLayout() {
    }

    private static Map<String, Field> index() {
        Map<String, Field> map = new LinkedHashMap<>();
        for (Field f : FIELDS) {
            map.put(f.name(), f);
        }
        return Map.copyOf(map);
    }

    public static Field lookup(String name) {
        return name == null ? null : BY_NAME.get(name);
    }

    public static boolean isKnownBuiltin(String name) {
        return name != null && BY_NAME.containsKey(name);
    }

    /** Generates the canonical GLSL 450 {@code std140} UBO block matching {@code IrisUniformWriter}. */
    public static String glslStd140UboBlock() {
        StringBuilder sb = new StringBuilder(1600);
        sb.append("layout(std140, set = 0, binding = 0) uniform IrisUniforms {\n");
        for (Field f : FIELDS) {
            sb.append("    ").append(f.glslType()).append(' ').append(f.name()).append(";\n");
        }
        sb.append("    vec4 customUniforms[").append(CUSTOM_UNIFORM_SLOTS).append("];\n");
        sb.append("};\n");
        return sb.toString();
    }

    /** Emits canonical UBO block, custom uniform slot defines, compat aliases, and zero defaults. */
    public static void appendCanonicalDecls(StringBuilder out, Iterable<String[]> declaredUniforms,
                                            Iterable<String> compatUniforms,
                                            Map<String, Integer> customSlots,
                                            Map<String, String> customTypes) {
        out.append(glslStd140UboBlock());
        for (String[] u : declaredUniforms) {
            String type = u[0], name = u[1], arr = u[2];
            if (isKnownBuiltin(name)) {
                continue;
            }
            Integer slot = customSlots == null ? null : customSlots.get(name);
            if (slot != null && slot >= 0 && slot < CUSTOM_UNIFORM_SLOTS && arr.isEmpty()) {
                String cType = customTypes != null && customTypes.containsKey(name) ? customTypes.get(name) : type;
                out.append("#define ").append(name).append(' ').append(customUniformExpr(cType, slot)).append('\n');
            } else if (arr.isEmpty()) {
                out.append("const ").append(type).append(' ').append(name).append(" = ")
                    .append(zeroGlslValue(type)).append(";\n");
            } else {
                out.append(type).append(' ').append(name).append(arr).append(";\n");
            }
        }
        if (compatUniforms != null) {
            for (String compat : compatUniforms) {
                String mapped = compatUniformDecl(compat);
                if (mapped != null) {
                    out.append(mapped).append('\n');
                }
            }
        }
    }

    private static String customUniformExpr(String glslType, int slot) {
        String ref = "customUniforms[" + slot + "]";
        return switch (glslType) {
            case "int" -> "int(" + ref + ".x)";
            case "uint" -> "uint(" + ref + ".x)";
            case "bool" -> "(" + ref + ".x != 0.0)";
            case "vec2" -> "(" + ref + ".xy)";
            case "ivec2" -> "ivec2(" + ref + ".xy)";
            case "vec3" -> "(" + ref + ".xyz)";
            case "ivec3" -> "ivec3(" + ref + ".xyz)";
            case "vec4" -> "(" + ref + ")";
            case "ivec4" -> "ivec4(" + ref + ")";
            default -> "(" + ref + ".x)";
        };
    }

    private static String zeroGlslValue(String glslType) {
        return switch (glslType) {
            case "float" -> "0.0";
            case "int" -> "0";
            case "uint" -> "0u";
            case "bool" -> "false";
            case "vec2", "vec3", "vec4", "mat2", "mat3", "mat4" -> glslType + "(0.0)";
            case "ivec2", "ivec3", "ivec4" -> glslType + "(0)";
            case "uvec2", "uvec3", "uvec4" -> glslType + "(0u)";
            case "bvec2", "bvec3", "bvec4" -> glslType + "(false)";
            default -> glslType.startsWith("mat") ? (glslType + "(0.0)") : "0.0";
        };
    }

    private static String compatUniformDecl(String compat) {
        if (compat == null) return null;
        return switch (compat) {
            case "mat4 _dx12_modelView" -> "#define _dx12_modelView gbufferModelView";
            case "mat4 _dx12_modelViewInverse" -> "#define _dx12_modelViewInverse gbufferModelViewInverse";
            case "mat4 _dx12_projection" -> "#define _dx12_projection gbufferProjection";
            case "mat4 _dx12_projectionInverse" -> "#define _dx12_projectionInverse gbufferProjectionInverse";
            case "mat3 _dx12_normalMatrix" -> "#define _dx12_normalMatrix mat3(gbufferModelView)";
            case "vec4 _dx12_fogColor" -> "#define _dx12_fogColor vec4(fogColor, 1.0)";
            case "float _dx12_fogStart" -> "#define _dx12_fogStart fogStart";
            case "float _dx12_fogEnd" -> "#define _dx12_fogEnd fogEnd";
            case "float _dx12_fogDensity" -> "const float _dx12_fogDensity = 0.0;";
            default -> null;
        };
    }
}
