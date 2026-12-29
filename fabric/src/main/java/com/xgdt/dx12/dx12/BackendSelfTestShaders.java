package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.resources.Identifier;

/**
 * P4: pipeline self-test — 内嵌官方启动期 critical shader 的 GLSL 原文
 * （提取自 assets/minecraft/shaders/core/），编译官方真实 RenderPipeline
 * 全链路：GLSL -> shaderc SPIR-V -> spvc 反射/rebind -> HLSL SM5.1 ->
 * d3dcompiler DXBC -> root signature + 双 PSO。
 */
@Environment(EnvType.CLIENT)
final class BackendSelfTestShaders {
    private static final String CORE_GUI_VSH = """
        #version 330

        // Can't moj_import in things used during startup, when resource packs don't exist.
        // This is a copy of dynamicimports.glsl and projection.glsl
        layout(std140) uniform DynamicTransforms {
            mat4 ModelViewMat;
            vec4 ColorModulator;
            vec3 ModelOffset;
            mat4 TextureMat;
        };
        layout(std140) uniform Projection {
            mat4 ProjMat;
        };

        in vec3 Position;
        in vec4 Color;

        out vec4 vertexColor;

        void main() {
            gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

            vertexColor = Color;
        }
        """;

    private static final String CORE_GUI_FSH = """
        #version 330

        // Can't moj_import in things used during startup, when resource packs don't exist.
        // This is a copy of dynamicimports.glsl
        layout(std140) uniform DynamicTransforms {
            mat4 ModelViewMat;
            vec4 ColorModulator;
            vec3 ModelOffset;
            mat4 TextureMat;
        };

        in vec4 vertexColor;

        out vec4 fragColor;

        void main() {
            vec4 color = vertexColor;
            if (color.a == 0.0) {
                discard;
            }
            fragColor = color * ColorModulator;
        }
        """;

    private static final String CORE_POSITION_TEX_COLOR_VSH = """
        #version 330

        // Can't moj_import in things used during startup, when resource packs don't exist.
        // This is a copy of dynamicimports.glsl and projection.glsl
        layout(std140) uniform DynamicTransforms {
            mat4 ModelViewMat;
            vec4 ColorModulator;
            vec3 ModelOffset;
            mat4 TextureMat;
        };
        layout(std140) uniform Projection {
            mat4 ProjMat;
        };

        in vec3 Position;
        in vec2 UV0;
        in vec4 Color;

        out vec2 texCoord0;
        out vec4 vertexColor;

        void main() {
            gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

            texCoord0 = UV0;
            vertexColor = Color;
        }
        """;

    private static final String CORE_POSITION_TEX_COLOR_FSH = """
        #version 330

        // Can't moj_import in things used during startup, when resource packs don't exist.
        // This is a copy of dynamicimports.glsl
        layout(std140) uniform DynamicTransforms {
            mat4 ModelViewMat;
            vec4 ColorModulator;
            vec3 ModelOffset;
            mat4 TextureMat;
        };

        uniform sampler2D Sampler0;

        in vec2 texCoord0;
        in vec4 vertexColor;

        out vec4 fragColor;

        void main() {
            vec4 color = texture(Sampler0, texCoord0) * vertexColor;
            if (color.a == 0.0) {
                discard;
            }
            fragColor = color * ColorModulator;
        }
        """;

    /** 自检 shader 源：createDevice 时资源包未加载，用内嵌 GLSL 顶替真实 ShaderSource。 */
    static final ShaderSource EMBEDDED_SHADER_SOURCE = new ShaderSource() {
        @Override
        public String getShader(Identifier id, ShaderType type) {
            if (!id.getPath().startsWith("core/")) {
                return null;
            }
            return switch (id.getPath()) {
                case "core/gui" -> type == ShaderType.VERTEX ? CORE_GUI_VSH : CORE_GUI_FSH;
                case "core/position_tex_color" -> type == ShaderType.VERTEX
                    ? CORE_POSITION_TEX_COLOR_VSH : CORE_POSITION_TEX_COLOR_FSH;
                default -> null;
            };
        }

        @Override
        public CachedIncludeSource getInclude(Identifier id) {
            return null;
        }

        @Override
        public void close() {
        }
    };

    private BackendSelfTestShaders() {
    }
}
