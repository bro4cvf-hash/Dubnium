package com.xgdt.dx12.dx12;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * MC 26.3 RenderPearl draw-uniform ({@code ChunkSection} / {@code DynamicTransforms})
 * and clip-space transform (Y-unflip + OpenGL → D3D12 reverse-Z) patcher for adapted
 * Iris {@code gbuffers_*} vertex shaders.
 */
@Environment(EnvType.CLIENT)
final class IrisGbufferVsTransforms {
    private static final Pattern CBUFFER_B0_BODY_PAT =
        Pattern.compile("cbuffer\\s+IrisUniforms\\s*:\\s*register\\s*\\(\\s*b0\\s*\\)\\s*\\{([^}]*)\\}\\s*;");
    private static final Pattern CBUFFER_B1_PAT =
        Pattern.compile("cbuffer\\s+[A-Za-z0-9_]+\\s*:\\s*register\\s*\\(\\s*b1\\s*\\)");
    private static final Pattern CAM_POS_FIELD_PAT =
        Pattern.compile("float3\\s+([A-Za-z0-9_]+)\\s*:\\s*packoffset\\s*\\(\\s*c52\\s*\\)\\s*;");
    private static final Pattern MV_FIELD_PAT =
        Pattern.compile("(?:row_major\\s+)?float4x4\\s+([A-Za-z0-9_]+)\\s*:\\s*packoffset\\s*\\(\\s*c0\\s*\\)\\s*;");

    static final String CHUNK_SECTION_CBUFFER = """
        cbuffer Dx12DrawUniforms : register(b1)
        {
            int3 _dx12_chunkPos : packoffset(c0);
            float _dx12_chunkVis : packoffset(c0.w);
        };
        """;

    static final String DYNAMIC_TRANSFORMS_CBUFFER = """
        cbuffer Dx12DrawUniforms : register(b1)
        {
            row_major float4x4 _dx12_dtModelViewMat : packoffset(c0);
            row_major float4x4 _dx12_dtTextureMat : packoffset(c4);
            float4 _dx12_dtColorMod : packoffset(c8);
            float3 _dx12_dtModelOffset : packoffset(c9);
            float _dx12_dtPad : packoffset(c9.w);
        };
        """;

    private IrisGbufferVsTransforms() {}

    static @Nullable String resolvePositionOffsetExpr(String vsHlsl, boolean hasDrawUbo, boolean isChunkSection) {
        if (!hasDrawUbo) return null;
        if (isChunkSection) {
            String camField = findB0Field(vsHlsl, CAM_POS_FIELD_PAT);
            return camField != null
                ? "(float3(_dx12_chunkPos) - " + camField + ".xyz)"
                : "float3(_dx12_chunkPos)";
        }
        return "_dx12_dtModelOffset.xyz";
    }

    static String applyDrawUboAndClipFix(String vsHlsl, boolean hasDrawUbo, boolean isChunkSection) {
        String result = vsHlsl;
        StringBuilder prefix = new StringBuilder();
        Matcher b0m = CBUFFER_B0_BODY_PAT.matcher(result);
        boolean hasB0 = b0m.find();
        int b0End = hasB0 ? b0m.end() : 0;
        if (!hasB0) {
            prefix.append("cbuffer IrisUniforms : register(b0) { float4 _dx12_irisPad0; };\n");
        }
        if (hasDrawUbo && !CBUFFER_B1_PAT.matcher(result).find()) {
            prefix.append(isChunkSection ? CHUNK_SECTION_CBUFFER : DYNAMIC_TRANSFORMS_CBUFFER);
        }
        if (hasDrawUbo && !isChunkSection && hasB0) {
            String mvField = findFieldInBody(b0m.group(1), MV_FIELD_PAT);
            if (mvField != null) {
                String head = result.substring(0, b0End);
                String body = result.substring(b0End)
                    .replaceAll("\\b" + Pattern.quote(mvField) + "\\b", "_dx12_dtModelViewMat");
                result = head + body;
            }
        }
        if (prefix.length() > 0) result = prefix + result;
        return injectClipSpaceFix(result);
    }

    private static String injectClipSpaceFix(String vsHlsl) {
        String retToken = "return stage_output;";
        String posVar = "stage_output.gl_Position";
        int retIdx = vsHlsl.lastIndexOf(retToken);
        if (retIdx < 0) {
            retToken = "return o;";
            posVar = "o.gl_Position";
            retIdx = vsHlsl.lastIndexOf(retToken);
        }
        if (retIdx < 0) return vsHlsl;
        String patch = "    " + posVar + ".y = -" + posVar + ".y;\n"
            + "    " + posVar + ".z = (" + posVar + ".w - " + posVar + ".z) * 0.5f;\n";
        return vsHlsl.substring(0, retIdx) + patch + vsHlsl.substring(retIdx);
    }

    private static @Nullable String findB0Field(String hlsl, Pattern fieldPat) {
        Matcher m = CBUFFER_B0_BODY_PAT.matcher(hlsl);
        return m.find() ? findFieldInBody(m.group(1), fieldPat) : null;
    }

    private static @Nullable String findFieldInBody(String body, Pattern fieldPat) {
        Matcher m = fieldPat.matcher(body);
        return m.find() ? m.group(1) : null;
    }
}
