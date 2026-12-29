package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.util.ShaderCompileException;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.Spvc;
import org.lwjgl.util.spvc.SpvcHLSLResourceBinding;
import org.lwjgl.util.spvc.SpvcHlslVertexAttributeRemap;
import org.lwjgl.util.spvc.SpvcReflectedResource;

/**
 * SPIRV-Cross HLSL 后端与错误/decoration 辅助方法（从 {@link Dx12IntermediaryShaderModule} 拆出）。
 */
@Environment(EnvType.CLIENT)
final class IntermediaryShaderHlsl {
    private IntermediaryShaderHlsl() {
    }

    /**
     * 用 spvc HLSL 后端（SPVC_BACKEND_HLSL=2）把（已 rebind 的）SPIR-V 转成
     * HLSL，shader model 5.1（SPVC_COMPILER_OPTION_HLSL_SHADER_MODEL=51）。
     * 原生层随后用 d3dcompiler_47 把 HLSL 编成 vs_5_1/ps_5_1 字节码。
     */
    static String toHlsl(String name, @Nullable ByteBuffer spirv,
        List<Dx12IntermediaryShaderModule.SpvVariable> inputs, boolean isVertex)
        throws ShaderCompileException {
        if (spirv == null) {
            throw new IllegalStateException("Attempt to use invalid shader");
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer pointer = stack.callocPointer(1);
            throwIfError(Spvc.spvc_context_create(pointer), "Couldn't create spvc context");
            long context = pointer.get(0);
            try {
                throwIfError(Spvc.spvc_context_parse_spirv(context, spirv.asIntBuffer(),
                    (long) (spirv.remaining() / 4), pointer), "Couldn't parse spirv");
                long ir = pointer.get(0);
                throwIfError(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_HLSL, ir, 1, pointer),
                    "Couldn't create HLSL compiler");
                long compiler = pointer.get(0);
                throwIfError(Spvc.spvc_compiler_create_compiler_options(compiler, pointer),
                    "Couldn't create compiler options");
                long options = pointer.get(0);
                throwIfError(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_SHADER_MODEL, 51), "Couldn't set HLSL shader model");
                // P6 修复：GLSL 的 gl_PointSize / gl_PointCoord 在 SPIRV-Cross HLSL
                // 后端默认不支持（SPVC_ERROR_UNSUPPORTED_SPIRV）。vanilla
                // debug_point 管线（ShaderManager 必需）在 debug_point.vsh 里写
                // gl_PointSize = LineWidth，若不启用兼容选项则编译失败 → ShaderManager
                // apply() 抛异常 → 资源包全部移除 → UI 黑屏。启用后 spvc 会把点大小
                // 输出映射到 SV_PointSize / PSIZE 语义，点坐标映射为 PSIZE/语义。
                throwIfError(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_POINT_SIZE_COMPAT, 1),
                    "Couldn't set HLSL point size compat");
                throwIfError(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_POINT_COORD_COMPAT, 1),
                    "Couldn't set HLSL point coord compat");
                throwIfError(Spvc.spvc_compiler_install_compiler_options(compiler, options),
                    "Couldn't install compiler options");
                // Fix S2：为顶点着色器输入注入 D3D12 语义，避免 spvc 后端不生成正确语义导致
                // CreateGraphicsPipelineState E_INVALIDARG。location 0 → POSITION，其余 → TEXCOORD<n>。
                if (isVertex && !inputs.isEmpty()) {
                    int prevLoc = -1;
                    for (Dx12IntermediaryShaderModule.SpvVariable input : inputs) {
                        int loc = spirv.asIntBuffer().get(input.locationOffset());
                        if (loc != prevLoc) {
                            // BUG-02 fix: 语义按 SPIR-V location 分配（rebind 后 location 与顶点
                            // 格式元素顺序一致：0→POSITION, n→TEXCOORD(n-1)），与 Dx12Device
                            // buildVertexInputElements 的 attribLocation 对齐。原实现按反射顺序
                            // （GLSL 声明顺序）分配，text.vsh 声明 Position,Color,UV0（格式为
                            // Position,UV0,Color）→ Color 得 TEXCOORD0、UV0 得 TEXCOORD1，
                            // 与 input layout 互换：TEXCOORD0 读 UV0 数据、TEXCOORD1 读 Color
                            // 数据 → 字形采样坐标错误（GUI 文字消失/错乱）。
                            String semantic = (loc == 0) ? "POSITION" : ("TEXCOORD" + (loc - 1));
                            SpvcHlslVertexAttributeRemap remap = SpvcHlslVertexAttributeRemap.calloc(stack);
                            remap.location(loc);
                            remap.semantic(stack.UTF8(semantic));
                            throwIfError(Spvc.spvc_compiler_hlsl_add_vertex_attribute_remap(
                                compiler, remap, 1), "Couldn't add vertex attribute remap");
                            prevLoc = loc;
                        }
                    }
                }
                int compileResult = Spvc.spvc_compiler_compile(compiler, pointer);
                if (compileResult != 0) {
                    // P6 诊断：附加 SPIRV-Cross 内部错误描述（如具体哪个 builtin/指令不支持），
                    // 便于定位剩余管线编译失败的具体原因。
                    String detail = Spvc.spvc_context_get_last_error_string(context);
                    throwIfError(compileResult, "Couldn't compile HLSL"
                        + (detail != null && !detail.isEmpty() ? ": " + detail : ""));
                }
                long address = pointer.get(0);
                String hlsl = MemoryUtil.memUTF8(address);
                // P7 诊断：打印 raw spvc 输出，确认 }}; 来自 spvc 还是注入逻辑
                // P29：全量 HLSL dump 是同步 I/O 洪泛（每帧数千行），仅 verbose 模式输出。
                if (Dx12Native.LOG_VERBOSE
                        && (name.contains("gui") || name.contains("debug") || name.contains("position")
                        || name.contains("animate") || name.contains("sprite") || name.contains("text")
                        || name.contains("entity") || name.contains("item"))) {
                    System.err.println("[dx12-java] [" + name + "] RAW spvc HLSL:\n" + hlsl);
                }
                // Fix S2：语义通过 spvc_compiler_hlsl_add_vertex_attribute_remap 在编译前注入，
                // 确保 spvc HLSL 后端输出正确的 D3D12 语义（POSITION/TEXCOORD<n>）。
                String result = hlsl;
                // P7 诊断：打印 raw spvc 输出，确认语义已正确生成
                // P27：条件同步包含 animate/sprite，确保 animate_sprite_blit 的完整 HLSL 也输出
                // P29：同 RAW dump，全量 HLSL 仅 verbose 模式输出，避免同步 I/O 洪泛。
                if (Dx12Native.LOG_VERBOSE
                        && (name.contains("gui") || name.contains("debug") || name.contains("position")
                        || name.contains("animate") || name.contains("sprite") || name.contains("text")
                        || name.contains("entity") || name.contains("item"))) {
                    System.err.println("[dx12-java] [" + name + "] spvc HLSL (no inject):\n" + result);
                }
                return result;
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
    }

    static String spvToHlsl(String name, ByteBuffer spirv,
        List<SpvModule.Reflection.InterfaceVariable> inputs, boolean isVertex,
        int pushConstantSlot) throws ShaderCompileException {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            PointerBuffer pointer = stack.callocPointer(1);
            throwIfError(Spvc.spvc_context_create(pointer), "Couldn't create spvc context");
            long context = pointer.get(0);
            try {
                throwIfError(Spvc.spvc_context_parse_spirv(context, spirv.asIntBuffer(),
                    (long) (spirv.remaining() / 4), pointer), "Couldn't parse spirv");
                long ir = pointer.get(0);
                throwIfError(Spvc.spvc_context_create_compiler(context, Spvc.SPVC_BACKEND_HLSL, ir, 1, pointer),
                    "Couldn't create HLSL compiler");
                long compiler = pointer.get(0);
                throwIfError(Spvc.spvc_compiler_create_compiler_options(compiler, pointer),
                    "Couldn't create compiler options");
                long options = pointer.get(0);
                throwIfError(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_SHADER_MODEL, 51), "Couldn't set HLSL shader model");
                throwIfError(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_POINT_SIZE_COMPAT, 1),
                    "Couldn't set HLSL point size compat");
                throwIfError(Spvc.spvc_compiler_options_set_uint(options,
                    Spvc.SPVC_COMPILER_OPTION_HLSL_POINT_COORD_COMPAT, 1),
                    "Couldn't set HLSL point coord compat");
                throwIfError(Spvc.spvc_compiler_install_compiler_options(compiler, options),
                    "Couldn't install compiler options");
                if (pushConstantSlot >= 0) {
                    SpvcHLSLResourceBinding rb = SpvcHLSLResourceBinding.calloc(stack);
                    Spvc.spvc_hlsl_resource_binding_init(rb);
                    rb.stage(isVertex ? 0 : 4);
                    rb.desc_set(Spvc.SPVC_HLSL_PUSH_CONSTANT_DESC_SET);
                    rb.binding(Spvc.SPVC_HLSL_PUSH_CONSTANT_BINDING);
                    rb.cbv().register_space(0).register_binding(pushConstantSlot);
                    throwIfError(Spvc.spvc_compiler_hlsl_add_resource_binding(compiler, rb),
                        "Couldn't bind push constant register");
                }
                if (isVertex && !inputs.isEmpty()) {
                    for (SpvModule.Reflection.InterfaceVariable input : inputs) {
                        int loc = input.location();
                        String semantic = (loc == 0) ? "POSITION" : ("TEXCOORD" + (loc - 1));
                        SpvcHlslVertexAttributeRemap remap = SpvcHlslVertexAttributeRemap.calloc(stack);
                        remap.location(loc);
                        remap.semantic(stack.UTF8(semantic));
                        throwIfError(Spvc.spvc_compiler_hlsl_add_vertex_attribute_remap(
                            compiler, remap, 1), "Couldn't add vertex attribute remap");
                    }
                }
                int compileResult = Spvc.spvc_compiler_compile(compiler, pointer);
                if (compileResult != 0) {
                    String detail = Spvc.spvc_context_get_last_error_string(context);
                    throwIfError(compileResult, "Couldn't compile HLSL"
                        + (detail != null && !detail.isEmpty() ? ": " + detail : ""));
                }
                return MemoryUtil.memUTF8(pointer.get(0));
            } finally {
                Spvc.spvc_context_destroy(context);
            }
        }
    }

    static void throwIfError(int result, String message) throws ShaderCompileException {
        if (result != 0) {
            String name = switch (result) {
                case -1 -> "SPVC_ERROR_INVALID_SPIRV";
                case -2 -> "SPVC_ERROR_UNSUPPORTED_SPIRV";
                case -3 -> "SPVC_ERROR_OUT_OF_MEMORY";
                case -4 -> "SPVC_ERROR_INVALID_ARGUMENT";
                default -> Integer.toString(result);
            };
            throw new ShaderCompileException(message + " (" + name + ")");
        }
    }

    /** 读取 SPIR-V 二进制中某 decoration（33=BINDING / 30=LOCATION）的字节偏移。 */
    static int getDecorationOffset(long compiler, SpvcReflectedResource resource,
        int decoration, IntBuffer returnBuffer) throws ShaderCompileException {
        if (!Spvc.spvc_compiler_get_binary_offset_for_decoration(compiler, resource.id(),
            decoration, returnBuffer)) {
            throw new ShaderCompileException(
                "Couldn't find byte offset for location decoration of " + resource.nameString());
        }
        return returnBuffer.get(0);
    }
}
