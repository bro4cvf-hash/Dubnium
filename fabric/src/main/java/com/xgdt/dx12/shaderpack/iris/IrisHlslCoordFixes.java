package com.xgdt.dx12.shaderpack.iris;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Post-SPIRV-Cross HLSL coordinate and math fixes for DirectXmod's D3D12 backend:
 * <ul>
 *   <li>Flips {@code gl_FragCoord.y} to OpenGL bottom-up origin inside NDC reconstruction.</li>
 *   <li>Flips fullscreen {@code TEXCOORD0} {@code uv.y} inside {@code (float3(uv, z) * 2.0f) - 1.0f}
 *       (both 1-line and 2-line SPIRV-Cross forms), leaving {@code Sample()}/{@code Load()} untouched.</li>
 *   <li>Guards {@code pow(a, b)} against negative/zero bases via {@code _dx12_pow}.</li>
 * </ul>
 */
final class IrisHlslCoordFixes {
    private static final Pattern POW_CALL = Pattern.compile("\\bpow\\s*\\(");
    private static final Pattern IRIS_UNIFORMS_CBUFFER = Pattern.compile(
        "cbuffer\\s+IrisUniforms(?:\\s*:\\s*register\\s*\\(\\s*b\\d+\\s*\\))?\\s*\\{[^}]*};?",
        Pattern.DOTALL);
    private static final Pattern VIEW_HEIGHT_DECL = Pattern.compile(
        "float\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*:\\s*packoffset\\s*\\(\\s*c57\\.y\\s*\\)");
    private static final Pattern FRAGCOORD_NDC_XY = Pattern.compile(
        "(float[34]\\s*\\(\\s*(?:float3\\s*\\(\\s*)?\\(*)gl_FragCoord\\.xy(?=\\s*[/*])");
    private static final Pattern FRAGCOORD_RAW_VAR = Pattern.compile(
        "\\bfloat2\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*gl_FragCoord\\.xy\\s*;");
    private static final Pattern FRAGCOORD_VAR_NDC_XY = Pattern.compile(
        "(float[34]\\s*\\(\\s*(?:float3\\s*\\(\\s*)?\\(*)([A-Za-z_][A-Za-z0-9_]*)(?=\\s*[/*])");
    private static final Pattern FRAGCOORD_SCALED_UV_VAR = Pattern.compile(
        "\\bfloat2\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*gl_FragCoord\\.xy\\s*[/*][^;]+;");
    private static final Pattern TEXCOORD0_INPUT = Pattern.compile(
        "\\bfloat2\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*:\\s*TEXCOORD0\\s*;");
    private static final Pattern FLOAT3_FROM_UV_DECL = Pattern.compile(
        "float3\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*float3\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*,\\s*[^;)]+\\)\\s*;");
    private static final Pattern NDC_FROM_TMP = Pattern.compile(
        "\\(\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\*\\s*2\\.0f?\\s*\\)(\\s*-\\s*1\\.0f)");
    private static final Pattern NDC_INLINE_UV = Pattern.compile(
        "(\\(\\s*float[34]\\(\\s*)([A-Za-z_][A-Za-z0-9_]*)(\\s*,\\s*[^)]+?\\)\\s*\\*\\s*2\\.0f?\\s*\\)\\s*-\\s*1\\.0f)");
    private static final Pattern REPROJ_NDC_TO_UV = Pattern.compile(
        "(\\(\\(\\s*[A-Za-z_][A-Za-z0-9_]*\\.xy\\s*/\\s*[A-Za-z_][A-Za-z0-9_]*(?:\\.w)?\\.xx\\s*\\)\\s*\\*\\s*)0\\.5f(\\s*\\)\\s*\\+\\s*0\\.5f\\.xx)");
    private static final String SAFE_POW_HELPERS = """
        float  _dx12_pow(float  a, float  b) { return pow(max(a, 1e-6f), b); }
        float2 _dx12_pow(float2 a, float2 b) { return pow(max(a, 1e-6f.xx), b); }
        float3 _dx12_pow(float3 a, float3 b) { return pow(max(a, 1e-6f.xxx), b); }
        float4 _dx12_pow(float4 a, float4 b) { return pow(max(a, 1e-6f.xxxx), b); }
        float2 _dx12_pow(float2 a, float  b) { return pow(max(a, 1e-6f.xx), b); }
        float3 _dx12_pow(float3 a, float  b) { return pow(max(a, 1e-6f.xxx), b); }
        float4 _dx12_pow(float4 a, float  b) { return pow(max(a, 1e-6f.xxxx), b); }
        """;

    private IrisHlslCoordFixes() {}

    /**
     * Flips {@code gl_FragCoord.y} to OpenGL bottom-up origin only inside NDC-reconstruction
     * expressions (including {@code float2} intermediates derived from {@code gl_FragCoord.xy}),
     * leaving D3D12 top-down {@code int2(gl_FragCoord.xy)} Load() and Sample() untouched.
     */
    static String flipFragCoordNdcY(String hlsl) {
        if (!hlsl.contains("gl_FragCoord.xy")) return hlsl;
        Matcher vh = VIEW_HEIGHT_DECL.matcher(hlsl);
        String out = hlsl;
        if (vh.find()) {
            String viewHeight = vh.group(1);
            String flipped = "float2(gl_FragCoord.x, " + viewHeight + " - gl_FragCoord.y)";
            out = FRAGCOORD_NDC_XY.matcher(out).replaceAll("$1" + Matcher.quoteReplacement(flipped));

            Set<String> rawVars = new HashSet<>();
            Matcher rawDecl = FRAGCOORD_RAW_VAR.matcher(out);
            while (rawDecl.find()) rawVars.add(rawDecl.group(1));
            if (!rawVars.isEmpty()) {
                Matcher mv = FRAGCOORD_VAR_NDC_XY.matcher(out);
                StringBuilder sb = new StringBuilder();
                while (mv.find()) {
                    String v = mv.group(2);
                    String repl = rawVars.contains(v)
                        ? mv.group(1) + "float2(" + v + ".x, " + viewHeight + " - " + v + ".y)"
                        : mv.group(0);
                    mv.appendReplacement(sb, Matcher.quoteReplacement(repl));
                }
                mv.appendTail(sb);
                out = sb.toString();
            }
        }

        if (out.contains("2.0")) {
            Set<String> fragUvVars = new HashSet<>();
            Matcher uvDecl = FRAGCOORD_SCALED_UV_VAR.matcher(out);
            while (uvDecl.find()) fragUvVars.add(uvDecl.group(1));
            if (!fragUvVars.isEmpty()) {
                out = flipUvNdcYVars(out, fragUvVars);
            }
        }
        return out;
    }

    /**
     * Flips top-down fullscreen {@code TEXCOORD0} {@code uv.y} to OpenGL bottom-up inside
     * {@code (float3(uv, z) * 2.0f) - 1.0f} / {@code (float4(uv, z, 1.0f) * 2.0f) - 1.0f}
     * NDC reconstructions (both inline 1-line and 2-line {@code float3 tmp = float3(uv, z);
     * ... (tmp * 2.0f) - 1.0f} SPIRV-Cross forms). When an NDC input was flipped, also flips
     * reprojected OpenGL NDC-to-UV {@code ((pos.xy / w.xx) * 0.5f) + 0.5f.xx} back to top-down
     * for history buffer lookup (e.g. TAA). Leaves {@code Sample()}, {@code Load()}, and
     * {@code tmp.xy} texture reads untouched.
     */
    static String flipUvNdcY(String hlsl) {
        if (!hlsl.contains("TEXCOORD0") || !hlsl.contains("2.0")) return hlsl;
        Set<String> uvVars = new HashSet<>();
        Matcher tc = TEXCOORD0_INPUT.matcher(hlsl);
        while (tc.find()) uvVars.add(tc.group(1));
        if (uvVars.isEmpty()) return hlsl;
        return flipUvNdcYVars(hlsl, uvVars);
    }

    private static String flipUvNdcYVars(String hlsl, Set<String> uvVars) {

        // 1-line form: (float3(uv, depth) * 2.0f) - 1.0f or (float4(uv, z, 1.0f) * 2.0f) - 1.0f
        Matcher m1 = NDC_INLINE_UV.matcher(hlsl);
        StringBuilder sb1 = new StringBuilder();
        while (m1.find()) {
            String v = m1.group(2);
            String repl = uvVars.contains(v)
                ? m1.group(1) + "float2(" + v + ".x, 1.0f - " + v + ".y)" + m1.group(3)
                : m1.group(0);
            m1.appendReplacement(sb1, Matcher.quoteReplacement(repl));
        }
        m1.appendTail(sb1);
        String out = sb1.toString();

        // 2-line form: float3 tmp = float3(uv, depth); ... (tmp * 2.0f) - 1.0f
        Set<String> tmpVars = new HashSet<>();
        Matcher decl = FLOAT3_FROM_UV_DECL.matcher(out);
        while (decl.find()) {
            if (uvVars.contains(decl.group(2))) tmpVars.add(decl.group(1));
        }
        if (!tmpVars.isEmpty()) {
            Matcher m2 = NDC_FROM_TMP.matcher(out);
            StringBuilder sb2 = new StringBuilder();
            while (m2.find()) {
                String tmp = m2.group(1);
                String repl = tmpVars.contains(tmp)
                    ? "(float3(" + tmp + ".x, 1.0f - " + tmp + ".y, " + tmp + ".z) * 2.0f)" + m2.group(2)
                    : m2.group(0);
                m2.appendReplacement(sb2, Matcher.quoteReplacement(repl));
            }
            m2.appendTail(sb2);
            out = sb2.toString();
        }

        // Flip reprojected OpenGL bottom-up NDC->UV back to top-down for history lookups
        // only when this shader also had an input UV flipped into OpenGL bottom-up NDC.
        if (!out.equals(hlsl) && out.contains("0.5f.xx")) {
            out = REPROJ_NDC_TO_UV.matcher(out).replaceAll("$1float2(0.5f, -0.5f)$2");
        }
        return out;
    }

    static String guardPowCalls(String hlsl) {
        if (!POW_CALL.matcher(hlsl).find()) return hlsl;
        String replaced = POW_CALL.matcher(hlsl).replaceAll("_dx12_pow(");
        Matcher cm = IRIS_UNIFORMS_CBUFFER.matcher(replaced);
        int at = cm.find() ? cm.end() : 0;
        return replaced.substring(0, at) + "\n" + SAFE_POW_HELPERS + "\n" + replaced.substring(at);
    }
}
