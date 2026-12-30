package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.nio.ByteBuffer;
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
                ? "(float3(_dx12_chunkPos - int3(floor(" + camField + ".xyz))) - frac(" + camField + ".xyz))"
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
                result = result.substring(0, b0End)
                    + result.substring(b0End).replaceAll("\\b" + Pattern.quote(mvField) + "\\b", "_dx12_dtModelViewMat");
            }
        }
        if (prefix.length() > 0) result = prefix + result;
        return injectClipSpaceFix(result);
    }

    /** Remaps OpenGL clip depth [-w, w] to D3D12 reversed-Z [w, 0] (no Y-flip; computeGlProjection keeps +m11). */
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
        String patch = "    " + posVar + ".z = (" + posVar + ".w - " + posVar + ".z) * 0.5f;\n";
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

    /** Creates fallback G-buffer texture/view pair: 0=white, 1=64x64 noise, 2=normal, 3=black, 4=zero. */
    static long @Nullable [] createFallbackTexAndView(long ctx, int kind) {
        if (kind == 1) {
            int w = 64, h = 64, bytes = w * h * 4;
            long staging = Dx12Native.dx12CreateBuffer(GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, bytes);
            if (staging == 0L) return null;
            ByteBuffer buf = Dx12Native.dx12MapBuffer(staging, 0L, bytes, false, true);
            if (buf == null) { Dx12Native.dx12DestroyResource(staging); return null; }
            int state = 0x9E3779B9;
            for (int i = 0; i < bytes; i++) {
                state ^= state << 13; state ^= state >>> 17; state ^= state << 5;
                buf.put(i, (byte) (state >>> 24));
            }
            Dx12Native.dx12UnmapBuffer(staging);
            long tex = Dx12Native.dx12CreateTexture(
                GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST, GpuFormat.RGBA8_UNORM.ordinal(), w, h, 1, 1);
            if (tex == 0L) { Dx12Native.dx12DestroyResource(staging); return null; }
            Dx12Native.dx12WriteToTexture(ctx, staging, 0L, w, h, tex, 0, 0, 0, 0);
            long view = Dx12Native.dx12CreateTextureView(tex, 0, 1);
            if (view == 0L) { Dx12Native.dx12DestroyResource(tex); Dx12Native.dx12DestroyResource(staging); return null; }
            return new long[] {tex, view, staging};
        }
        float r = kind == 2 ? (128f / 255f) : (kind == 0 ? 1f : 0f);
        float g = r, b = (kind == 0 || kind == 2) ? 1f : 0f, a = kind == 4 ? 0f : 1f;
        long tex = Dx12Native.dx12CreateTexture(
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.RGBA8_UNORM.ordinal(), 1, 1, 1, 1);
        if (tex == 0L) return null;
        Dx12Native.dx12ClearColorTexture(ctx, tex, r, g, b, a);
        long view = Dx12Native.dx12CreateTextureView(tex, 0, 1);
        if (view == 0L) { Dx12Native.dx12DestroyResource(tex); return null; }
        return new long[] {tex, view, 0L};
    }
}
