package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.preprocessor.GlslPreprocessor;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.blaze3d.vulkan.glsl.ShaderCompileException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.ShaderDefines;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;

/**
 * DX12 着色器编译器：GLSL -> SPIR-V（shaderc）-> 反射 + rebind（spvc）->
 * HLSL SM5.1（spvc）。镜像官方 {@code com.mojang.blaze3d.vulkan.glsl.GlslCompiler}，
 * 仅把最后的 "创建 Vulkan shader module" 换成 "输出 HLSL 字符串"（DXBC 编译在
 * 原生层 D3DCompile 完成）。
 */
@Environment(EnvType.CLIENT)
public class Dx12ShaderCompiler implements AutoCloseable {
    /** Returns true if any diagnostic shader override env var or flag file is active. */
    public static boolean hasAnyDiagOverride() {
        return ShaderCompilerDiag.hasAnyDiagOverride();
    }

    public static boolean isDiagGreen() {
        return ShaderCompilerDiag.isDiagGreen();
    }

    public static boolean isDiagWhite() {
        return ShaderCompilerDiag.isDiagWhite();
    }

    private final long shaderCompiler;
    private final long shaderOptions;
    private final ShaderDefines globalDefines;

    private static final java.util.regex.Pattern GL_POSITION_ASSIGN_PATTERN =
        java.util.regex.Pattern.compile("(?m)^([ \\t]*gl_Position\\s*=\\s*[^;]+;)$");

    public Dx12ShaderCompiler() {
        this.shaderCompiler = Shaderc.shaderc_compiler_initialize();
        this.shaderOptions = Shaderc.shaderc_compile_options_initialize();
        Shaderc.shaderc_compile_options_set_target_env(this.shaderOptions, 0, 0x402000);  // Vulkan 1.2
        Shaderc.shaderc_compile_options_set_auto_bind_uniforms(this.shaderOptions, true);
        Shaderc.shaderc_compile_options_set_auto_map_locations(this.shaderOptions, true);
        // Must preserve GLSL uniform/struct names for spvc reflection (opt=2 strips
        // them to _17_19, breaking pipeline/gui and falling back to OpenGL).
        // Final GPU optimization runs in native D3DCompile(D3DCOMPILE_OPTIMIZATION_LEVEL3).
        Shaderc.shaderc_compile_options_set_generate_debug_info(this.shaderOptions);
        Shaderc.shaderc_compile_options_set_optimization_level(this.shaderOptions, 0);
        this.globalDefines = ShaderDefines.builder()
            .define("gl_VertexID", "gl_VertexIndex")
            .define("gl_InstanceID", "gl_InstanceIndex")
            .build();
    }

    /**
     * GLSL -> SPIR-V（shaderc），并立即用 spvc 反射出绑定信息。
     * 对应官方 {@code GlslCompiler.createIntermediary}。
     */
    public Dx12IntermediaryShaderModule createIntermediary(String filename, String source, ShaderType type)
        throws ShaderCompileException {
        source = GlslPreprocessor.injectDefines(source, this.globalDefines);
        int shaderType = type == ShaderType.FRAGMENT ? 1 : 0;  // SHADERC_FRAGMENT_SHADER=1, VERTEX=0
        ByteBuffer sourceBuffer = MemoryUtil.memUTF8(source, false);
        ByteBuffer filenameBuffer = MemoryUtil.memUTF8(filename);
        ByteBuffer entrypointBuffer = MemoryUtil.memUTF8("main");
        long result = Shaderc.shaderc_compile_into_spv(this.shaderCompiler, sourceBuffer,
            shaderType, filenameBuffer, entrypointBuffer, this.shaderOptions);
        try {
            int status = Shaderc.shaderc_result_get_compilation_status(result);
            if (status != 0) {
                throw new ShaderCompileException(
                    "Couldn't parse GLSL: " + Shaderc.shaderc_result_get_error_message(result));
            }
            ByteBuffer spirv = Shaderc.shaderc_result_get_bytes(result);
            ByteBuffer copy = MemoryUtil.memCalloc(spirv.remaining());
            MemoryUtil.memCopy(spirv, copy);
            return Dx12IntermediaryShaderModule.createFromSpirv(filename, copy);
        } finally {
            Shaderc.shaderc_result_release(result);
            MemoryUtil.memFree(entrypointBuffer);
            MemoryUtil.memFree(filenameBuffer);
            MemoryUtil.memFree(sourceBuffer);
        }
    }

    /**
     * 组装一条管线的着色器：收集绑定（addToBindGroup）-> rebind（重写
     * SPIR-V binding/location）-> 输出 HLSL。
     * 对应官方 {@code GlslCompiler.compile}。
     */
    public Dx12CompiledShader compile(RenderPipeline pipeline,
        Dx12IntermediaryShaderModule vertex, Dx12IntermediaryShaderModule fragment,
        boolean flipY)
        throws ShaderCompileException {
        return this.compile(pipeline, vertex, fragment, flipY, false);
    }

    /**
     * 组装一条管线的着色器，支持为延迟天空 pass 注入 reverse-Z 远平面深度钳制。
     */
    public Dx12CompiledShader compile(RenderPipeline pipeline,
        Dx12IntermediaryShaderModule vertex, Dx12IntermediaryShaderModule fragment,
        boolean flipY, boolean deferredSky)
        throws ShaderCompileException {
        List<Dx12BindGroupEntry> entries = new ArrayList<>();
        ShaderCompilerBindGroup.addToBindGroup(entries, vertex, pipeline);
        ShaderCompilerBindGroup.addToBindGroup(entries, fragment, pipeline);

        List<String> vertexOutputNames = new ArrayList<>();
        for (Dx12IntermediaryShaderModule.SpvVariable variable : vertex.outputs()) {
            vertexOutputNames.add(variable.name());
        }
        List<String> vertexInputNames = new ArrayList<>();
        for (VertexFormat vertexFormat : pipeline.getVertexFormatBindings()) {
            if (vertexFormat == null) continue;
            for (VertexFormatElement attribute : vertexFormat.getElements()) {
                vertexInputNames.add(attribute.name());
            }
        }
        // 克隆 SPIR-V 工作副本：原始缓存模块不可变，避免多次 rebind() 互相污染。
        Dx12IntermediaryShaderModule vertexWork = vertex.cloneForCompile();
        Dx12IntermediaryShaderModule fragmentWork = fragment.cloneForCompile();
        vertexWork.rebind(vertexInputNames, entries);
        fragmentWork.rebind(vertexOutputNames, entries);

        String vertexHlsl = vertexWork.toHlsl(true);
        String fragmentHlsl = fragmentWork.toHlsl(false);
        // P31/P31c：在 GUI 离屏 pass（flipY=true，仅 GuiItemAtlas / PictureInPicture 离屏图集）
        // 中，对该 pass 内**所有**管线注入 gl_Position.y 翻转，抵消这些 pass 的 invertY=true
        // 正交投影在 D3D12（NDC Y 向上）下多出的一次 Y 镜像。
        // Fix ATLAS-BAKE-VFLIP（图集烘制 Y 镜像）：ANIMATE_SPRITE_BLIT /
        // ANIMATE_SPRITE_INTERPOLATE 无深度附件，被 P31 的 flipY 判定排除，故**无条件**注入。
        String pipelineLocation = pipeline.getLocation().toString();
        boolean isAtlasBake = pipelineLocation.contains("animate_sprite");
        boolean needsYFlip = isAtlasBake || flipY;
        // P28 诊断：打印 pipelineLocation + flipY + needsYFlip，便于追踪注入路径（P29：仅 verbose 输出）
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] [P28] " + pipelineLocation + " flipY=" + flipY + " needsYFlip=" + needsYFlip);
            System.err.flush();
        }
        if (needsYFlip) {
            String before = vertexHlsl;
            vertexHlsl = injectVertexYFlip(vertexHlsl);
            if (Dx12Native.LOG_VERBOSE) {
                if (!before.equals(vertexHlsl)) {
                    System.err.println("[dx12-java] [P28] inject Y-flip into " + pipelineLocation + " vertex HLSL");
                    System.err.flush();
                } else {
                    System.err.println("[dx12-java] [P28] WARN: no gl_Position assignment found in " + pipelineLocation
                        + " vertex HLSL, Y-flip NOT injected");
                    System.err.flush();
                }
            }
        }
        if (deferredSky) {
            String before = vertexHlsl;
            boolean zZeroToOne = SkyFarPlane.isZeroToOneDepth();
            vertexHlsl = SkyFarPlane.patchVertexShader(vertexHlsl, zZeroToOne);
            if (Dx12Native.LOG_VERBOSE) {
                if (!before.equals(vertexHlsl)) {
                    System.err.println("[dx12-java] [SKY] patched far-plane clamp (zZeroToOne="
                        + zZeroToOne + ") into " + pipelineLocation);
                    System.err.flush();
                } else {
                    System.err.println("[dx12-java] [SKY] WARN: no gl_Position assignment found in "
                        + pipelineLocation + " vertex HLSL, far-plane clamp NOT injected");
                    System.err.flush();
                }
            }
        }
        String[] diagResult = ShaderCompilerDiag.applyDiagnostics(
            pipelineLocation, flipY, vertexHlsl, fragmentHlsl);
        vertexHlsl = diagResult[0];
        fragmentHlsl = diagResult[1];
        // Fix S2：语义名称由 toHlsl() 通过 spvc_compiler_hlsl_add_vertex_attribute_remap 注入，
        // 基准 é vertex.inputs() (SPIR-V unique inputs após rebind), não vertexInputNames (formato).
        // BUG-01 fix: usar vertex.inputs().size() garante alinhamento com spvc remap count.
        List<String> semanticNames = new ArrayList<>();
        for (int i = 0; i < vertex.inputs().size(); ++i) {
            semanticNames.add(i == 0 ? "POSITION" : ("TEXCOORD" + (i - 1)));
        }
        return new Dx12CompiledShader(vertexHlsl, fragmentHlsl, entries, vertexInputNames, semanticNames);
    }

    @Override
    public void close() {
        Shaderc.shaderc_compile_options_release(this.shaderOptions);
        Shaderc.shaderc_compiler_release(this.shaderCompiler);
    }

    /**
     * P28：在 spvc 生成的顶点 HLSL 中，于每个 {@code gl_Position = ...;} 赋值后插入
     * {@code gl_Position.y = -gl_Position.y;}，把 GL bottom-up NDC 修正为 D3D12
     * top-down NDC（图集 blit 专用；ortho 下 w=1，clip 空间直接翻转 Y 即正确）。
     */
    private static String injectVertexYFlip(String hlsl) {
        java.util.regex.Matcher m = GL_POSITION_ASSIGN_PATTERN.matcher(hlsl);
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
}
