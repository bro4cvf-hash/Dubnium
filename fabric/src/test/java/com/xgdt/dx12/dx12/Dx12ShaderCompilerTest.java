package com.xgdt.dx12.dx12;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Dx12ShaderCompilerTest {

    private static final String SAMPLE_SCREENQUAD_HLSL = """
            static float4 gl_Position;
            static int gl_VertexIndex;
            static float2 texCoord;

            struct SPIRV_Cross_Input
            {
                uint gl_VertexIndex : SV_VertexID;
            };

            struct SPIRV_Cross_Output
            {
                float2 texCoord : TEXCOORD0;
                float4 gl_Position : SV_Position;
            };

            void vert_main()
            {
                float2 uv = float2(float((gl_VertexIndex << 1) & 2), float(gl_VertexIndex & 2));
                gl_Position = float4((uv * 2.0f) + (-1.0f).xx, 0.0f, 1.0f);
                texCoord = uv;
            }

            SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input)
            {
                gl_VertexIndex = int(stage_input.gl_VertexIndex);
                vert_main();
                SPIRV_Cross_Output stage_output;
                stage_output.gl_Position = gl_Position;
                stage_output.texCoord = texCoord;
                return stage_output;
            }
            """;

    @Test
    void detectsScreenQuadVertexShaderNames() {
        assertTrue(Dx12ShaderCompiler.isScreenQuadVertexShader("minecraft:core/screenquad"));
        assertTrue(Dx12ShaderCompiler.isScreenQuadVertexShader("core/screenquad"));
        assertTrue(Dx12ShaderCompiler.isScreenQuadVertexShader("custom:post/screenquad"));
        assertFalse(Dx12ShaderCompiler.isScreenQuadVertexShader("minecraft:core/entity"));
        assertFalse(Dx12ShaderCompiler.isScreenQuadVertexShader(null));
    }

    @Test
    void flipsTexCoordYWithoutTouchingGlPosition() {
        String patched = Dx12ShaderCompiler.flipScreenQuadTexCoordY(SAMPLE_SCREENQUAD_HLSL);
        assertTrue(patched.contains(
                "    stage_output.texCoord = texCoord;\n"
                + "    stage_output.texCoord.y = 1.0f - stage_output.texCoord.y;\n"));
        assertFalse(patched.contains("gl_Position.y = -gl_Position.y;"));
    }

    @Test
    void lightmapFragIsNotDoubleFlippedByDiag() {
        String frag = "void frag_main()\n{\n    fragColor = float4(texCoord, 0.0f, 1.0f);\n}\n";
        String[] res = ShaderCompilerDiag.applyDiagnostics("minecraft:pipeline/lightmap", false,
                SAMPLE_SCREENQUAD_HLSL, frag);
        assertEquals(frag, res[1]);
    }
}
