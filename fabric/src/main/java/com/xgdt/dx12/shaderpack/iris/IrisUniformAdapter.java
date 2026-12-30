package com.xgdt.dx12.shaderpack.iris;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Maps Iris/OptiFine built-in uniforms and samplers to DirectXmod's existing
 * {@code ShaderPackUniforms : register(b0)} layout and render-target endpoints.
 */
public final class IrisUniformAdapter {
    /** Exact mirror of {@code ShaderPackRendererShaders.UNIFORM_HEADER} (512 bytes / b0). */
    public static final String UNIFORM_HEADER = """
        cbuffer ShaderPackUniforms : register(b0)
        {
            float4 Viewport;
            float4 Time;
            float4 CameraPosition;
            float4 SunDirection;
            float4 PassParams;
            float4 Sky;
            float4 SkyColor;
            float4 SunsetColor;
            float4 Misc;
            float4x4 InvViewProj;
            float4x4 ViewRotation;
            float4 Options[6];
            float4x4 ViewProj;
            float4x4 PrevViewProj;
            float4 PrevCameraPosition;
        };
        """;

    /** Full ordered Iris UBO layout covering standard matrices, vectors, scalars, and custom slots. */
    public static final String FULL_IRIS_CBUFFER = IrisUniformLayout.HLSL_CBUFFER;

    public record UniformMapping(String irisName, String hlslType, String dx12Expression, boolean approximate) {
    }

    public static final List<UniformMapping> MAPPINGS = List.of(
        new UniformMapping("viewWidth", "float", "Viewport.x", false),
        new UniformMapping("viewHeight", "float", "Viewport.y", false),
        new UniformMapping("aspectRatio", "float", "(Viewport.x * Viewport.w)", false),
        new UniformMapping("frameTime", "float", "Time.z", false),
        new UniformMapping("frameTimeCounter", "float", "Time.x", false),
        new UniformMapping("frameCounter", "int", "int(Time.y)", false),
        new UniformMapping("worldTime", "int", "int(Time.w)", false),
        new UniformMapping("cameraPosition", "float3", "CameraPosition.xyz", false),
        new UniformMapping("previousCameraPosition", "float3", "PrevCameraPosition.xyz", false),
        new UniformMapping("sunPosition", "float3", "(SunDirection.xyz * 100.0)", true),
        new UniformMapping("moonPosition", "float3", "(-SunDirection.xyz * 100.0)", true),
        new UniformMapping("sunAngle", "float", "Sky.x", false),
        new UniformMapping("skyColor", "float3", "SkyColor.rgb", false),
        new UniformMapping("fogColor", "float3", "lerp(SkyColor.rgb, SunsetColor.rgb, 0.25)", true),
        new UniformMapping("rainStrength", "float", "(1.0 - Sky.z)", true),
        new UniformMapping("wetness", "float", "(1.0 - Sky.z)", true),
        new UniformMapping("near", "float", "0.05", true),
        new UniformMapping("far", "float", "max(Misc.x, 16.0)", false),
        new UniformMapping("gbufferModelView", "float4x4", "ViewRotation", true),
        new UniformMapping("gbufferModelViewInverse", "float4x4", "transpose(ViewRotation)", true),
        new UniformMapping("gbufferProjection", "float4x4", "mul(ViewProj, transpose(ViewRotation))", true),
        new UniformMapping("gbufferProjectionInverse", "float4x4", "mul(ViewRotation, InvViewProj)", true),
        new UniformMapping("gbufferPreviousModelView", "float4x4", "ViewRotation", true),
        new UniformMapping("gbufferPreviousProjection", "float4x4", "mul(PrevViewProj, transpose(ViewRotation))", true)
    );

    private static final Map<String, UniformMapping> BY_NAME = indexMappings();

    private IrisUniformAdapter() {
    }

    private static Map<String, UniformMapping> indexMappings() {
        Map<String, UniformMapping> map = new LinkedHashMap<>();
        for (UniformMapping m : MAPPINGS) {
            map.put(m.irisName(), m);
        }
        return Map.copyOf(map);
    }

    public static UniformMapping lookup(String irisName) {
        if (irisName == null) {
            return null;
        }
        return BY_NAME.get(irisName);
    }

    public static String resolveSamplerEndpoint(String samplerName) {
        return resolveSamplerEndpoint(samplerName, Map.of());
    }

    public static String resolveSamplerEndpoint(String samplerName, Map<String, String> overrides) {
        if (samplerName == null || samplerName.isBlank()) {
            return "scene_color";
        }
        String override = overrides == null ? null : overrides.get(samplerName);
        if (override != null && !override.isBlank()) {
            return override;
        }
        String lower = samplerName.toLowerCase(Locale.ROOT);
        if (lower.startsWith("colortex")) {
            String suffix = lower.substring("colortex".length());
            try {
                int idx = Integer.parseInt(suffix);
                if (idx >= 0 && idx <= 19) {
                    return "fx:" + idx;
                }
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return switch (lower) {
            case "gcolor" -> "fx:0";
            case "gdepth" -> "fx:1";
            case "gnormal" -> "fx:2";
            case "composite" -> "fx:3";
            case "gaux1" -> "fx:4";
            case "gaux2" -> "fx:5";
            case "gaux3" -> "fx:6";
            case "gaux4" -> "fx:7";
            case "depthtex0", "gdepthtex" -> "depthtex0";
            case "depthtex1", "depthtex2" -> "depthtex1";
            case "noisetex" -> "noisetex";
            case "normals" -> "normals";
            case "specular" -> "specular";
            case "shadowtex0" -> "shadowtex0";
            case "shadowtex1" -> "shadowtex1";
            case "shadowcolor0" -> "shadowcolor0";
            case "shadowcolor1" -> "shadowcolor1";
            case "dhdepthtex", "dhdepthtex0", "dhdepthtex1",
                 "vxdepthtexopaque", "vxdepthtextrans" -> "shadowtex0";
            case "tex", "textureatlas" -> "texture:" + samplerName;
            default -> lower.startsWith("shadow") ? "scene_depth" : ("texture:" + samplerName);
        };
    }

    /**
     * Generates an HLSL compatibility prelude exposing requested Iris uniforms from {@code b0}.
     */
    public static String generateHlslPrelude(Collection<String> usedUniforms) {
        return generateHlslPrelude(usedUniforms, true);
    }

    public static String generateHlslPrelude(Collection<String> usedUniforms, boolean includeUniformHeader) {
        StringBuilder out = new StringBuilder(1024);
        if (includeUniformHeader) {
            out.append(UNIFORM_HEADER).append('\n');
        }
        if (usedUniforms == null || usedUniforms.isEmpty()) {
            return out.toString();
        }
        out.append("// Iris uniform compatibility mappings (backed by ShaderPackUniforms : b0)\n");
        for (String name : usedUniforms) {
            UniformMapping mapping = BY_NAME.get(name);
            if (mapping != null) {
                out.append("#define ").append(mapping.irisName()).append(' ')
                    .append('(').append(mapping.dx12Expression()).append(")\n");
            }
        }
        return out.toString();
    }
}
