package com.xgdt.dx12.dx12;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * DX12 shader helper utilities for MC 26.3 RenderPearl.
 *
 * <p>GLSL -&gt; SPIR-V compilation and binding assignment now run in RenderPearl's
 * {@code PipelineBuilder}; SPIR-V -&gt; HLSL conversion runs in {@link IntermediaryShaderHlsl}.
 * This class retains only the Y-flip vertex transform and diagnostic flag accessors.
 */
@Environment(EnvType.CLIENT)
public final class Dx12ShaderCompiler {
    private static final Pattern GL_POSITION_ASSIGN_PATTERN =
        Pattern.compile("(?m)^([ \\t]*gl_Position\\s*=\\s*[^;]+;)$");
    private static final Pattern VS_OUTPUT_STRUCT_PATTERN =
        Pattern.compile("struct\\s+SPIRV_Cross_Output\\s*\\{([^}]*)\\};");
    private static final Pattern PS_INPUT_STRUCT_PATTERN =
        Pattern.compile("struct\\s+SPIRV_Cross_Input\\s*\\{([^}]*)\\};");
    private static final Pattern TEXCOORD_FIELD_PATTERN =
        Pattern.compile("(?m)^\\s*([a-zA-Z0-9_]+\\s+[a-zA-Z0-9_]+\\s*:\\s*(TEXCOORD\\d+)\\s*;)");
    private static final Pattern SWITCH_DISCARD_NO_BREAK_PATTERN =
        Pattern.compile("(default:|case\\s+[^:]+:)(\\s*\\{\\s*discard;\\s*)(\\})");

    private Dx12ShaderCompiler() {
    }

    public static boolean hasAnyDiagOverride() {
        return ShaderCompilerDiag.hasAnyDiagOverride();
    }

    public static boolean isDiagGreen() {
        return ShaderCompilerDiag.isDiagGreen();
    }

    public static boolean isDiagWhite() {
        return ShaderCompilerDiag.isDiagWhite();
    }

    /**
     * Injects {@code gl_Position.y = -gl_Position.y;} after every {@code gl_Position = ...;}
     * assignment in spvc-generated HLSL for offscreen {@code flipY} and {@code animate_sprite}
     * passes.
     */
    static String injectVertexYFlip(String hlsl) {
        Matcher m = GL_POSITION_ASSIGN_PATTERN.matcher(hlsl);
        StringBuilder sb = new StringBuilder();
        int last = 0;
        int count = 0;
        while (m.find()) {
            String stmt = m.group(1);
            String indent = stmt.substring(0, stmt.length() - stmt.stripLeading().length());
            sb.append(hlsl, last, m.start());
            sb.append(stmt).append('\n').append(indent).append("gl_Position.y = -gl_Position.y;");
            last = m.end();
            count++;
        }
        if (count == 0) {
            return hlsl;
        }
        sb.append(hlsl.substring(last));
        return sb.toString();
    }

    /**
     * Ensures {@code SPIRV_Cross_Input} in fragment HLSL declares any {@code TEXCOORD<n>}
     * semantics emitted by vertex {@code SPIRV_Cross_Output} that the fragment shader skips.
     * Prevents {@code CreateGraphicsPipelineState} {@code E_INVALIDARG} when signature
     * packing shifts register slots (e.g. {@code animate_sprite_blit} skips {@code TEXCOORD0}).
     */
    static String alignPsInputsWithVsOutputs(String vsHlsl, String psHlsl) {
        Matcher vsM = VS_OUTPUT_STRUCT_PATTERN.matcher(vsHlsl);
        Matcher psM = PS_INPUT_STRUCT_PATTERN.matcher(psHlsl);
        if (!vsM.find() || !psM.find()) {
            return psHlsl;
        }
        String psBody = psM.group(1);
        java.util.Set<String> present = new java.util.HashSet<>();
        Matcher psFields = TEXCOORD_FIELD_PATTERN.matcher(psBody);
        while (psFields.find()) {
            present.add(psFields.group(2));
        }
        java.util.List<String> allFields = new java.util.ArrayList<>();
        boolean added = false;
        Matcher vsFields = TEXCOORD_FIELD_PATTERN.matcher(vsM.group(1));
        while (vsFields.find()) {
            String decl = vsFields.group(1);
            String sem = vsFields.group(2);
            if (!present.contains(sem)) {
                allFields.add("    " + decl);
                added = true;
            }
        }
        if (!added) {
            return psHlsl;
        }
        StringBuilder rebuilt = new StringBuilder();
        rebuilt.append("struct SPIRV_Cross_Input\n{\n");
        for (String line : allFields) {
            rebuilt.append(line).append('\n');
        }
        String trimmedPs = psBody.strip();
        if (!trimmedPs.isEmpty()) {
            rebuilt.append("    ").append(trimmedPs).append('\n');
        }
        rebuilt.append("};");
        return psHlsl.substring(0, psM.start()) + rebuilt + psHlsl.substring(psM.end());
    }

    /**
     * Inserts {@code break;} after bare {@code discard;} inside HLSL {@code switch}
     * {@code case}/{@code default} blocks so FXC ({@code ps_5_1}) does not reject SPIRV-Cross
     * output with {@code error X3533}/{@code X3537}.
     */
    static String fixFxcSwitchDiscard(String psHlsl) {
        if (psHlsl == null || !psHlsl.contains("discard;")) {
            return psHlsl;
        }
        return SWITCH_DISCARD_NO_BREAK_PATTERN.matcher(psHlsl).replaceAll("$1$2break;\n        $3");
    }
}
