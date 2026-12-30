package com.xgdt.dx12.dx12;

import com.xgdt.dx12.shaderpack.iris.IrisSpvBridge;
import com.xgdt.dx12.shaderpack.iris.IrisUniformAdapter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShaderPackRendererShadersTest {
    private static final Pattern CBUFFER_FIELD = Pattern.compile(
        "^\\s*(float4x4|float4)(?:\\s+)([A-Za-z_][A-Za-z0-9_]*(?:\\[\\d+])?)\\s*;");

    @Test
    void uniformRingMatchesNativeCommandRingAndSupportsAtLeastSixteenPasses() {
        assertEquals(4, ShaderPackRendererShaders.UNIFORM_FRAMES);
        assertTrue(ShaderPackRendererShaders.UNIFORM_PASSES >= 16);
        assertEquals(
            ShaderPackRendererShaders.UNIFORM_FRAMES * ShaderPackRendererShaders.UNIFORM_PASSES,
            ShaderPackRendererShaders.UNIFORM_RING);
    }

    @Test
    void irisUniformHeaderMatchesRendererUniformHeaderExactly() {
        List<String> expected = extractFields(ShaderPackRendererShaders.UNIFORM_HEADER);
        List<String> actual = extractFields(IrisUniformAdapter.UNIFORM_HEADER);
        assertEquals(expected, actual);

        int byteSize = 0;
        for (String field : expected) {
            if (field.startsWith("float4x4 ")) {
                byteSize += 64;
            } else if (field.endsWith("[6]")) {
                byteSize += 16 * 6;
            } else {
                byteSize += 16;
            }
        }
        assertEquals(ShaderPackRendererShaders.UNIFORM_DATA_BYTES, byteSize);
    }

    @Test
    void fullscreenVsOutputsMatchIrisNormalizedPixelShaderInputs() {
        assertTrue(ShaderPackRendererShaders.FULLSCREEN_VS.contains("SV_POSITION"));
        assertTrue(ShaderPackRendererShaders.FULLSCREEN_VS.contains("TEXCOORD0"));

        List<String> warnings = new ArrayList<>();
        String normalized = IrisSpvBridge.normalizeHlsl("""
            cbuffer ShaderPackUniforms : register(b0) { float4 dummy; };
            cbuffer IrisUniforms : register(b0) { float frameTimeCounter; };
            Texture2D<float4> colortex0 : register(t5);
            SamplerState _colortex0_sampler : register(s5);
            struct SPIRV_Cross_Input { float2 texcoord : TEXCOORD0; };
            float4 main(SPIRV_Cross_Input stage_input) : SV_Target0 {
                return colortex0.Sample(_colortex0_sampler, stage_input.texcoord) * frameTimeCounter;
            }
            """, List.of("frameTimeCounter"), warnings);
        assertFalse(normalized.contains("cbuffer ShaderPackUniforms"));
        assertFalse(normalized.contains("cbuffer IrisUniforms"));
        assertTrue(normalized.contains("register(t0)"));
        assertTrue(normalized.contains("register(s0)"));
        assertTrue(normalized.contains("TEXCOORD0"));
        assertTrue(normalized.contains("SV_Target0"));
        assertTrue(normalized.contains("#define frameTimeCounter (Time.x)"));
    }

    private static List<String> extractFields(String cbufferSource) {
        List<String> fields = new ArrayList<>();
        for (String line : cbufferSource.split("\\R")) {
            Matcher m = CBUFFER_FIELD.matcher(line);
            if (m.find()) {
                fields.add(m.group(1) + " " + m.group(2));
            }
        }
        return fields;
    }
}
