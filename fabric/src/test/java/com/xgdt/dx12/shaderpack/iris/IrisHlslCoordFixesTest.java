package com.xgdt.dx12.shaderpack.iris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class IrisHlslCoordFixesTest {
    private static final String CBUFFER_WITH_VIEW_HEIGHT = """
        cbuffer IrisUniforms : register(b0)
        {
            float viewWidth : packoffset(c57.x);
            float viewHeight : packoffset(c57.y);
        };
        """;

    @Test
    void flipsRawFragCoordIntermediateOnlyInNdcExpr() {
        String hlsl = CBUFFER_WITH_VIEW_HEIGHT + """
            float4 main(float4 gl_FragCoord : SV_Position) : SV_Target0
            {
                float2 fc = gl_FragCoord.xy;
                float z = depthTex.Load(int3(int2(fc), 0)).x;
                float3 ndc = (float3(fc / float2(viewWidth, viewHeight), z) * 2.0f) - 1.0f;
                return float4(ndc, 1.0f);
            }
            """;

        String actual = IrisHlslCoordFixes.flipFragCoordNdcY(hlsl);

        assertTrue(actual.contains("depthTex.Load(int3(int2(fc), 0))"),
            "Load() must keep top-down raw fragCoord");
        assertTrue(
            actual.contains("float3(float2(fc.x, viewHeight - fc.y) / float2(viewWidth, viewHeight), z)"),
            "NDC reconstruction must flip raw fragCoord.y using viewHeight");
    }

    @Test
    void flipsScaledFragCoordUvIntermediateOnlyInInlineNdcExpr() {
        String hlsl = CBUFFER_WITH_VIEW_HEIGHT + """
            float4 main(float4 gl_FragCoord : SV_Position) : SV_Target0
            {
                float2 uv = gl_FragCoord.xy / float2(viewWidth, viewHeight);
                float4 color = tex.Sample(s, uv);
                float z = depthTex.Sample(s, uv).x;
                float3 ndc = (float3(uv, z) * 2.0f) - 1.0f;
                return color + float4(ndc, 0.0f);
            }
            """;

        String actual = IrisHlslCoordFixes.flipFragCoordNdcY(hlsl);

        assertTrue(actual.contains("tex.Sample(s, uv)"),
            "Sample() must keep top-down UV");
        assertTrue(actual.contains("depthTex.Sample(s, uv)"),
            "depth Sample() must keep top-down UV");
        assertTrue(actual.contains("(float3(float2(uv.x, 1.0f - uv.y), z) * 2.0f) - 1.0f"),
            "Inline NDC reconstruction must flip scaled UV.y");
    }

    @Test
    void flipsTwoLineFragCoordUvIntermediateWithoutTouchingLoad() {
        String hlsl = CBUFFER_WITH_VIEW_HEIGHT + """
            float4 main(float4 gl_FragCoord : SV_Position) : SV_Target0
            {
                float2 uv = gl_FragCoord.xy * invSize;
                float3 tmp = float3(uv, z);
                float d = depthTex.Load(int3(int2(tmp.xy * sz), 0)).x;
                float3 ndc = (tmp * 2.0f) - 1.0f;
                return float4(ndc + d, 1.0f);
            }
            """;

        String actual = IrisHlslCoordFixes.flipFragCoordNdcY(hlsl);

        assertTrue(actual.contains("depthTex.Load(int3(int2(tmp.xy * sz), 0))"),
            "Load() using tmp.xy must stay untouched");
        assertTrue(actual.contains("(float3(tmp.x, 1.0f - tmp.y, tmp.z) * 2.0f) - 1.0f"),
            "2-line NDC expr must flip tmp.y");
        assertFalse(actual.contains("(tmp * 2.0f) - 1.0f"),
            "Unflipped NDC expr should be replaced");
    }

    @Test
    void flipsScaledFragCoordUvWithoutTexCoord0Input() {
        String hlsl = """
            float4 main(float4 gl_FragCoord : SV_Position) : SV_Target0
            {
                float2 uv = gl_FragCoord.xy * invSize;
                float z = depthTex.Sample(s, uv).x;
                float3 ndc = (float3(uv, z) * 2.0f) - 1.0f;
                return float4(ndc, 1.0f);
            }
            """;

        assertEquals(hlsl, IrisHlslCoordFixes.flipUvNdcY(hlsl),
            "flipUvNdcY alone only applies when TEXCOORD0 is present");

        String actual = IrisHlslCoordFixes.flipFragCoordNdcY(hlsl);

        assertTrue(actual.contains("depthTex.Sample(s, uv)"),
            "Sample() must stay untouched");
        assertTrue(actual.contains("(float3(float2(uv.x, 1.0f - uv.y), z) * 2.0f) - 1.0f"),
            "flipFragCoordNdcY must flip scaled gl_FragCoord.xy UV even without TEXCOORD0");
    }

    @Test
    void flipsFloat4InlineUvNdcReconstruction() {
        String hlsl = """
            struct SPIRV_Cross_Input {
                float2 _192 : TEXCOORD0;
            };
            float4 main(SPIRV_Cross_Input stage_input) : SV_Target0
            {
                float3 dir = normalize(mul((float4(_192, 1.0f, 1.0f) * 2.0f) - 1.0f.xxxx, m).xyz);
                float4 nonUv = (float4(dir.xy, 0.5f, 1.0f) * 2.0f) - 1.0f.xxxx;
                return float4(dir, 1.0f) + nonUv;
            }
            """;

        String actual = IrisHlslCoordFixes.flipUvNdcY(hlsl);

        assertTrue(actual.contains("(float4(float2(_192.x, 1.0f - _192.y), 1.0f, 1.0f) * 2.0f) - 1.0f.xxxx"),
            "float4(uv, 1.0f, 1.0f) NDC reconstruction must flip uv.y");
        assertTrue(actual.contains("(float4(dir.xy, 0.5f, 1.0f) * 2.0f) - 1.0f.xxxx"),
            "Non-UV float4 expressions must stay untouched");
    }

    @Test
    void flipsTaaReprojectionNdcToTopDownUvWhenInputWasFlipped() {
        String hlsl = """
            struct SPIRV_Cross_Input {
                float2 _526 : TEXCOORD0;
            };
            float4 main(SPIRV_Cross_Input stage_input) : SV_Target0
            {
                float3 _917 = (float3(_526, _679.x) * 2.0f) - 1.0f.xxx;
                float4 _960 = mul(float4(_917, 1.0f), mPrev);
                float _962 = _960.w;
                float2 _1445 = ((_960.xy / _962.xx) * 0.5f) + 0.5f.xx;
                float2 _998 = ((_989.xy / _989.w.xx) * 0.5f) + 0.5f.xx;
                return _hist.SampleLevel(_hist_s, _1445, 0.0f) + float4(_998, 0.0f, 1.0f);
            }
            """;

        String actual = IrisHlslCoordFixes.flipUvNdcY(hlsl);

        assertTrue(actual.contains("(float3(float2(_526.x, 1.0f - _526.y), _679.x) * 2.0f) - 1.0f.xxx"),
            "Input NDC reconstruction must flip _526.y");
        assertTrue(actual.contains("((_960.xy / _962.xx) * float2(0.5f, -0.5f)) + 0.5f.xx"),
            "Solas-style reprojection (_960.xy / _962.xx) must flip Y back to top-down");
        assertTrue(actual.contains("((_989.xy / _989.w.xx) * float2(0.5f, -0.5f)) + 0.5f.xx"),
            "BSL/Complementary-style reprojection (_989.xy / _989.w.xx) must flip Y back to top-down");
    }

    @Test
    void doesNotFlipReprojectionWhenNoInputNdcWasFlipped() {
        String hlsl = """
            struct SPIRV_Cross_Input {
                float2 _526 : TEXCOORD0;
            };
            float4 main(SPIRV_Cross_Input stage_input) : SV_Target0
            {
                float2 uv = ((_960.xy / _962.xx) * 0.5f) + 0.5f.xx;
                return _hist.SampleLevel(_hist_s, uv, 0.0f);
            }
            """;

        assertEquals(hlsl, IrisHlslCoordFixes.flipUvNdcY(hlsl),
            "Reprojection must not be flipped unless an input NDC expression was flipped");
    }
}
