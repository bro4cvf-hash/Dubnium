package com.xgdt.dx12.shaderpack.iris;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.spvc.Spvc;

/**
 * Compiles preprocessed Vulkan GLSL into SPIR-V via LWJGL {@link Shaderc} and translates it to
 * HLSL SM 5.1 via LWJGL {@link Spvc}, normalized for DirectXmod's {@code ShaderPackRenderer}.
 */
public final class IrisSpvBridge {
    private static final Pattern DUPLICATE_B0 = Pattern.compile(
        "cbuffer\\s+ShaderPackUniforms\\s*:\\s*register\\s*\\(\\s*b0\\s*\\)\\s*\\{[^}]*};?",
        Pattern.DOTALL);
    private static final Pattern IRIS_UNIFORMS_CBUFFER = Pattern.compile(
        "cbuffer\\s+IrisUniforms(?:\\s*:\\s*register\\s*\\(\\s*b\\d+\\s*\\))?\\s*\\{[^}]*};?",
        Pattern.DOTALL);
    private static final Pattern CANONICAL_B0_CBUFFER = Pattern.compile(
        "cbuffer\\s+[A-Za-z_][A-Za-z0-9_]*\\s*:\\s*register\\s*\\(\\s*b0(?:\\s*,\\s*space0)?\\s*\\)");
    private static final Pattern TEXTURE_REG = Pattern.compile(
        "(Texture(?:2D|3D|Cube)(?:<[^>]+>)?\\s+[A-Za-z_][A-Za-z0-9_]*\\s*:\\s*register\\s*\\(\\s*t)(\\d+)(?:\\s*,\\s*space\\d+)?(\\s*\\))");
    private static final Pattern SAMPLER_REG = Pattern.compile(
        "(Sampler(?:State|ComparisonState)\\s+[A-Za-z_][A-Za-z0-9_]*\\s*:\\s*register\\s*\\(\\s*s)(\\d+)(?:\\s*,\\s*space\\d+)?(\\s*\\))");
    private static final Pattern RETURN_STAGE_OUTPUT = Pattern.compile(
        "(?m)^([ \\t]*)(return\\s+stage_output\\s*;)$");

    private IrisSpvBridge() {}

    public record TranslationResult(String hlsl, ByteBuffer spirv, List<String> warnings) {}

    public static class BridgeException extends RuntimeException {
        public BridgeException(String message) { super(message); }
        public BridgeException(String message, Throwable cause) { super(message, cause); }
    }

    public static boolean isShadercAvailable() {
        try {
            long compiler = Shaderc.shaderc_compiler_initialize();
            if (compiler == 0L) return false;
            Shaderc.shaderc_compiler_release(compiler);
            return true;
        } catch (UnsatisfiedLinkError | NoClassDefFoundError | ExceptionInInitializerError e) {
            return false;
        }
    }

    public static boolean isSpvcAvailable() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer ptr = stack.callocPointer(1);
            int rc = Spvc.spvc_context_create(ptr);
            long ctx = ptr.get(0);
            if (ctx != 0L) Spvc.spvc_context_destroy(ctx);
            return rc == 0;
        } catch (UnsatisfiedLinkError | NoClassDefFoundError | ExceptionInInitializerError e) {
            return false;
        }
    }

    public static boolean isAvailable() {
        return isShadercAvailable() && isSpvcAvailable();
    }

    public static TranslationResult translate(String name, String glsl450,
                                              IrisGlslPreprocessor.Stage stage,
                                              Collection<String> usedUniforms) {
        ByteBuffer spirv = compileToSpirv(name, glsl450, stage);
        String rawHlsl = spirvToHlslSm51(name, spirv);
        List<String> warnings = new ArrayList<>();
        String normalized = normalizeHlsl(rawHlsl, usedUniforms, warnings);
        return new TranslationResult(normalized, spirv, List.copyOf(warnings));
    }

    /** Translates canonical {@code IrisUniforms : register(b0)} GLSL without rewriting to v1 b0. */
    public static TranslationResult translateForFullUbo(String name, String glsl450,
                                                        IrisGlslPreprocessor.Stage stage) {
        ByteBuffer spirv = compileToSpirv(name, glsl450, stage);
        String rawHlsl = spirvToHlslSm51(name, spirv);
        List<String> warnings = new ArrayList<>();
        String normalized = normalizeHlslForFullUbo(rawHlsl, warnings);
        if (stage == IrisGlslPreprocessor.Stage.VERTEX && glsl450.contains("_dx12_fsUvFn()")) {
            normalized = injectFullscreenVertexYFlip(normalized);
        } else if (stage == IrisGlslPreprocessor.Stage.FRAGMENT && !name.startsWith("gb") && !name.startsWith("shadow")) {
            normalized = IrisHlslCoordFixes.flipUvNdcY(normalized);
        }
        return new TranslationResult(normalized, spirv, List.copyOf(warnings));
    }

    static String injectFullscreenVertexYFlip(String hlsl) {
        if (!hlsl.contains("stage_output.gl_Position")) return hlsl;
        return RETURN_STAGE_OUTPUT.matcher(hlsl)
            .replaceAll("$1stage_output.gl_Position.y = -stage_output.gl_Position.y;\n$1$2");
    }

    public static ByteBuffer compileToSpirv(String name, String glsl450, IrisGlslPreprocessor.Stage stage) {
        long compiler;
        try {
            compiler = Shaderc.shaderc_compiler_initialize();
        } catch (UnsatisfiedLinkError | NoClassDefFoundError | ExceptionInInitializerError e) {
            throw new BridgeException(
                "LWJGL shaderc native library is not loaded (often skipped when Vulkan loader is absent): "
                    + e.getMessage(), e);
        }
        if (compiler == 0L) {
            throw new BridgeException("shaderc_compiler_initialize returned 0 for " + name);
        }
        long options = 0L;
        long result = 0L;
        try {
            options = Shaderc.shaderc_compile_options_initialize();
            Shaderc.shaderc_compile_options_set_target_env(
                options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_1);
            Shaderc.shaderc_compile_options_set_optimization_level(
                options, Shaderc.shaderc_optimization_level_performance);
            int kind = switch (stage) {
                case VERTEX -> Shaderc.shaderc_glsl_vertex_shader;
                case FRAGMENT -> Shaderc.shaderc_glsl_fragment_shader;
                case COMPUTE -> Shaderc.shaderc_glsl_compute_shader;
            };
            ByteBuffer sourceBuf = null;
            ByteBuffer nameBuf = null;
            ByteBuffer entryBuf = null;
            try {
                sourceBuf = MemoryUtil.memUTF8(glsl450, false);
                nameBuf = MemoryUtil.memUTF8(name, true);
                entryBuf = MemoryUtil.memUTF8("main", true);
                result = Shaderc.shaderc_compile_into_spv(compiler, sourceBuf, kind, nameBuf, entryBuf, options);
            } finally {
                if (sourceBuf != null) MemoryUtil.memFree(sourceBuf);
                if (nameBuf != null) MemoryUtil.memFree(nameBuf);
                if (entryBuf != null) MemoryUtil.memFree(entryBuf);
            }
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != Shaderc.shaderc_compilation_status_success) {
                String msg = Shaderc.shaderc_result_get_error_message(result);
                throw new BridgeException("shaderc compile failed for '" + name + "': "
                    + (msg == null ? ("status " + status) : msg));
            }
            ByteBuffer bytes = Shaderc.shaderc_result_get_bytes(result);
            if (bytes == null || bytes.remaining() == 0) {
                throw new BridgeException("shaderc produced empty SPIR-V for '" + name + "'");
            }
            ByteBuffer copy = ByteBuffer.allocateDirect(bytes.remaining()).order(ByteOrder.nativeOrder());
            copy.put(bytes.duplicate()).flip();
            return copy;
        } finally {
            if (result != 0L) Shaderc.shaderc_result_release(result);
            if (options != 0L) Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    public static String spirvToHlslSm51(String name, ByteBuffer spirv) {
        if (spirv == null || spirv.remaining() < 4 || (spirv.remaining() % 4) != 0) {
            throw new BridgeException("Invalid SPIR-V byte buffer for '" + name + "'");
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer ptr = stack.callocPointer(1);
            int createRc;
            try {
                createRc = Spvc.spvc_context_create(ptr);
            } catch (UnsatisfiedLinkError | NoClassDefFoundError | ExceptionInInitializerError e) {
                throw new BridgeException("LWJGL spvc native library is not loaded: " + e.getMessage(), e);
            }
            checkSpvc(createRc, 0L, "spvc_context_create failed for " + name);
            long context = ptr.get(0);
            try {
                ByteBuffer dup = spirv.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                checkSpvc(Spvc.spvc_context_parse_spirv(context, dup.asIntBuffer(),
                    (long) (dup.remaining() / 4), ptr), context, "spvc_context_parse_spirv failed for " + name);
                long ir = ptr.get(0);
                checkSpvc(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_HLSL, ir, 1, ptr),
                    context, "spvc_context_create_compiler(HLSL) failed for " + name);
                long compiler = ptr.get(0);
                checkSpvc(Spvc.spvc_compiler_create_compiler_options(compiler, ptr),
                    context, "spvc_compiler_create_compiler_options failed for " + name);
                long options = ptr.get(0);
                checkSpvc(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_SHADER_MODEL, 51), context, "set HLSL SM 5.1 failed");
                checkSpvc(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_POINT_SIZE_COMPAT, 1), context, "set point size compat failed");
                checkSpvc(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_POINT_COORD_COMPAT, 1), context, "set point coord compat failed");
                checkSpvc(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_FLATTEN_MATRIX_VERTEX_INPUT_SEMANTICS, 1),
                    context, "set flatten matrix vertex input semantics failed");
                checkSpvc(Spvc.spvc_compiler_install_compiler_options(compiler, options),
                    context, "install spvc options failed");
                checkSpvc(Spvc.spvc_compiler_compile(compiler, ptr),
                    context, "spvc HLSL compile failed for " + name);
                return MemoryUtil.memUTF8(ptr.get(0));
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
    }

    public static String normalizeHlsl(String rawHlsl, Collection<String> usedUniforms, List<String> warnings) {
        String hlsl = rawHlsl == null ? "" : rawHlsl;
        hlsl = DUPLICATE_B0.matcher(hlsl).replaceAll("");
        if (IRIS_UNIFORMS_CBUFFER.matcher(hlsl).find()) {
            hlsl = IRIS_UNIFORMS_CBUFFER.matcher(hlsl).replaceAll("");
            warnings.add("Replaced IrisUniforms cbuffer with ShaderPackUniforms : register(b0) prelude.");
        }
        hlsl = renumberRegisters(hlsl, TEXTURE_REG);
        hlsl = renumberRegisters(hlsl, SAMPLER_REG);
        hlsl = IrisGlslPostFix.fixHlslLoopSampling(hlsl);
        String prelude = IrisUniformAdapter.generateHlslPrelude(usedUniforms, false);
        return prelude.isEmpty() ? hlsl : (prelude + "\n" + hlsl);
    }

    /**
     * Preserves canonical {@code cbuffer IrisUniforms : register(b0)} emitted by {@code spvc}
     * so live runtime matches {@code IrisUniformWriter}'s 2304B layout byte-for-byte.
     */
    public static String normalizeHlslForFullUbo(String rawHlsl, List<String> warnings) {
        String hlsl = rawHlsl == null ? "" : rawHlsl;
        hlsl = DUPLICATE_B0.matcher(hlsl).replaceAll("");
        hlsl = CANONICAL_B0_CBUFFER.matcher(hlsl).replaceFirst("cbuffer IrisUniforms : register(b0)");
        hlsl = stripSpaceKeepBinding(hlsl, TEXTURE_REG);
        hlsl = stripSpaceKeepBinding(hlsl, SAMPLER_REG);
        hlsl = IrisGlslPostFix.fixHlslLoopSampling(hlsl);
        hlsl = IrisHlslCoordFixes.flipFragCoordNdcY(hlsl);
        return IrisHlslCoordFixes.guardPowCalls(hlsl);
    }

    static String flipFragCoordNdcY(String hlsl) {
        return IrisHlslCoordFixes.flipFragCoordNdcY(hlsl);
    }

    /**
     * Standalone FXC-ready HLSL SM 5.1 normalization that preserves the translated
     * {@code IrisUniforms} cbuffer (for {@code Shaderc -> Spvc -> fxc.exe} verification).
     */
    public static String normalizeForFxc(String rawHlsl) {
        String hlsl = rawHlsl == null ? "" : rawHlsl;
        hlsl = stripSpaceKeepBinding(hlsl, TEXTURE_REG);
        hlsl = stripSpaceKeepBinding(hlsl, SAMPLER_REG);
        hlsl = IrisGlslPostFix.fixHlslLoopSampling(hlsl);
        return hlsl;
    }

    /**
     * Reorders/pads PS {@code SPIRV_Cross_Input} to match VS {@code SPIRV_Cross_Output} register-for-register
     * so D3D12 {@code CreateGraphicsPipelineState} never fails with {@code 0x80070057} when PS drops a varying.
     */
    public static String alignPsInputToVsOutput(String vsHlsl, String psHlsl) {
        if (vsHlsl == null || psHlsl == null) return psHlsl;
        Pattern vsPat = Pattern.compile("struct\\s+SPIRV_Cross_Output\\s*\\{([^}]*)}");
        Pattern psPat = Pattern.compile("struct\\s+SPIRV_Cross_Input\\s*\\{([^}]*)}");
        Matcher vm = vsPat.matcher(vsHlsl), pm = psPat.matcher(psHlsl);
        if (!vm.find() || !pm.find()) return psHlsl;
        Pattern fieldPat = Pattern.compile(
            "^\\s*((?:(?:nointerpolation|noperspective|linear|centroid|sample)\\s+)*[A-Za-z0-9_]+)\\s+([A-Za-z0-9_]+)\\s*:\\s*([A-Za-z0-9_]+)\\s*;\\s*$");
        java.util.LinkedHashMap<String, String[]> psFields = new java.util.LinkedHashMap<>();
        for (String line : pm.group(1).split("\\r?\\n")) {
            Matcher fm = fieldPat.matcher(line);
            if (fm.matches()) psFields.put(fm.group(3).toUpperCase(java.util.Locale.ROOT), new String[]{fm.group(1), fm.group(2), fm.group(3)});
            else if (!line.isBlank()) return psHlsl;
        }
        StringBuilder rebuilt = new StringBuilder("struct SPIRV_Cross_Input\n{\n");
        int pad = 0;
        for (String line : vm.group(1).split("\\r?\\n")) {
            Matcher fm = fieldPat.matcher(line);
            if (!fm.matches()) { if (!line.isBlank()) return psHlsl; continue; }
            String semKey = fm.group(3).toUpperCase(java.util.Locale.ROOT);
            String[] ps = psFields.remove(semKey);
            if (ps != null) rebuilt.append("    ").append(ps[0]).append(' ').append(ps[1]).append(" : ").append(ps[2]).append(";\n");
            else rebuilt.append("    ").append(fm.group(1)).append(" _dx12_pad_").append(pad++).append(" : ").append(fm.group(3)).append(";\n");
        }
        for (String[] rem : psFields.values()) {
            rebuilt.append("    ").append(rem[0]).append(' ').append(rem[1]).append(" : ").append(rem[2]).append(";\n");
        }
        rebuilt.append('}');
        return psHlsl.substring(0, pm.start()) + rebuilt + psHlsl.substring(pm.end());
    }

    private static String stripSpaceKeepBinding(String src, Pattern pattern) {
        Matcher m = pattern.matcher(src);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + m.group(2) + m.group(3)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String renumberRegisters(String src, Pattern pattern) {
        Matcher m = pattern.matcher(src);
        StringBuffer sb = new StringBuffer();
        int idx = 0;
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + (idx++) + m.group(3)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static void checkSpvc(int rc, long context, String msg) {
        if (rc != 0) {
            String detail = context != 0L ? Spvc.spvc_context_get_last_error_string(context) : null;
            throw new BridgeException(msg + (detail == null || detail.isEmpty() ? "" : ": " + detail)
                + " (rc=" + rc + ")");
        }
    }
}
