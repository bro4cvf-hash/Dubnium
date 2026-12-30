package com.xgdt.dx12.shaderpack.iris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class IrisShaderBridgeTest {
    @Test
    void detectsAndOrdersIrisPassesAndReportsUnsupported() {
        List<String> entries = List.of(
            "shaders/final.fsh",
            "shaders/composite10.fsh",
            "shaders/composite1.fsh",
            "shaders/composite.fsh",
            "shaders/composite.vsh",
            "shaders/deferred2.fsh",
            "shaders/deferred.fsh",
            "shaders/gbuffers_terrain.fsh",
            "shaders/gbuffers_water.vsh",
            "shaders/shadow.fsh"
        );
        IrisShaderPackDetector.DetectionResult result = IrisShaderPackDetector.detect(entries);
        assertTrue(result.isIrisPack());
        List<String> names = result.passes().stream()
            .map(IrisShaderPackDetector.PassEntry::name).toList();
        assertEquals(List.of("deferred", "deferred2", "composite", "composite1", "composite10", "final"), names);
        assertEquals("shaders/composite.vsh", result.passes().get(2).vertexPath());
        assertEquals(List.of("gbuffers_terrain", "gbuffers_water"), result.skippedGeometryPasses());
        assertEquals(List.of("shadow"), result.skippedShadowPasses());
        assertEquals(2, result.warnings().size());
    }

    @Test
    void rejectsDirectXmodNativePackWithPipelineJson() {
        IrisShaderPackDetector.DetectionResult result = IrisShaderPackDetector.detect(List.of(
            "shaders/pipeline.json",
            "shaders/final.fsh"
        ));
        assertFalse(result.isIrisPack());
    }

    @Test
    void resolvesIncludesPragmaOnceAndRejectsCycleAndTraversal() {
        Map<String, String> files = Map.of(
            "shaders/lib/common.glsl", "#pragma once\nfloat helper() { return 1.0; }\n",
            "shaders/lib/a.glsl", "#include \"b.glsl\"\n",
            "shaders/lib/b.glsl", "#include \"a.glsl\"\n"
        );
        String src = """
            #version 120
            #include "/lib/common.glsl"
            #include "/lib/common.glsl"
            void main() { gl_FragColor = vec4(helper()); }
            """;
        IrisGlslPreprocessor.PreprocessResult res = IrisGlslPreprocessor.preprocess(
            "shaders/final.fsh", src, IrisGlslPreprocessor.Stage.FRAGMENT, Map.of(), files::get);
        assertTrue(res.source().startsWith("#version 450 core\n"));
        assertTrue(res.source().contains("#define IS_IRIS 1"));
        assertTrue(res.source().contains("#define MC_VERSION 260300"));
        assertEquals(1, res.source().split("float helper", -1).length - 1);

        assertThrows(IllegalArgumentException.class, () -> IrisGlslPreprocessor.preprocess(
            "shaders/final.fsh", "#include \"/lib/a.glsl\"\n",
            IrisGlslPreprocessor.Stage.FRAGMENT, Map.of(), files::get));
        assertThrows(IllegalArgumentException.class, () -> IrisGlslPreprocessor.preprocess(
            "shaders/final.fsh", "#include \"../../secret.glsl\"\n",
            IrisGlslPreprocessor.Stage.FRAGMENT, Map.of(), files::get));
        assertThrows(IllegalArgumentException.class, () -> IrisGlslPreprocessor.preprocess(
            "shaders/final.fsh", "#include <stdio.h>\n",
            IrisGlslPreprocessor.Stage.FRAGMENT, Map.of(), files::get));
    }

    @Test
    void rewritesLegacyGlslAndParsesDrawBuffers() {
        String src = """
            #version 120
            uniform sampler2D colortex0;
            uniform float frameTimeCounter;
            varying vec2 texcoord;
            /* DRAWBUFFERS:012 */
            void main() {
                vec4 c = texture2D(colortex0, texcoord);
                gl_FragData[0] = c * frameTimeCounter;
                gl_FragData[1] = vec4(1.0);
            }
            """;
        IrisGlslPreprocessor.PreprocessResult res = IrisGlslPreprocessor.preprocess(
            "shaders/composite.fsh", src, IrisGlslPreprocessor.Stage.FRAGMENT,
            Map.of("option.BLOOM", "true"), p -> null);
        assertEquals(List.of(0, 1, 2), res.drawBuffers());
        assertEquals(List.of("colortex0"), res.samplers());
        assertEquals(List.of("frameTimeCounter"), res.uniforms());
        assertTrue(res.source().contains("#define BLOOM 1"));
        assertTrue(res.source().contains("layout(std140, set = 0, binding = 0) uniform IrisUniforms"));
        assertTrue(res.source().contains("layout(set = 0, binding = 0) uniform sampler2D colortex0;"));
        assertTrue(res.source().contains("in vec2 texcoord;"));
        assertTrue(res.source().contains("texture(colortex0, texcoord)"));
        assertTrue(res.source().contains("layout(location = 0) out vec4 _dx12_fragData0;"));
        assertTrue(res.source().contains("layout(location = 1) out vec4 _dx12_fragData1;"));
        assertEquals(List.of(0, 2, 3), IrisGlslPreprocessor.parseDrawBuffers("/* RENDERTARGETS: 0, 2, 3 */"));
    }

    @Test
    void mapsIrisUniformsAndSamplersToDirectXmodEndpoints() {
        assertEquals("fx:0", IrisUniformAdapter.resolveSamplerEndpoint("colortex0"));
        assertEquals("fx:2", IrisUniformAdapter.resolveSamplerEndpoint("colortex2"));
        assertEquals("depthtex0", IrisUniformAdapter.resolveSamplerEndpoint("depthtex0"));
        assertEquals("depthtex1", IrisUniformAdapter.resolveSamplerEndpoint("depthtex1"));
        assertEquals("noisetex", IrisUniformAdapter.resolveSamplerEndpoint("noisetex"));
        String prelude = IrisUniformAdapter.generateHlslPrelude(List.of("viewWidth", "frameTimeCounter"));
        assertTrue(prelude.contains("cbuffer ShaderPackUniforms : register(b0)"));
        assertTrue(prelude.contains("#define viewWidth (Viewport.x)"));
        assertTrue(prelude.contains("#define frameTimeCounter (Time.x)"));
    }

    @Test
    void buildsManifestWithPingPongAndFinalSceneColor() {
        Map<String, String> files = Map.of(
            "shaders/composite.fsh", """
                #version 120
                uniform sampler2D colortex0;
                /* DRAWBUFFERS:1 */
                void main() { gl_FragData[0] = texture2D(colortex0, vec2(0.5)); }
                """,
            "shaders/final.fsh", """
                #version 120
                uniform sampler2D colortex0;
                uniform sampler2D depthtex0;
                void main() { gl_FragColor = texture2D(colortex0, vec2(0.5)); }
                """
        );
        IrisShaderPackDetector.DetectionResult det = IrisShaderPackDetector.detect(files.keySet());
        IrisManifestBridge.IrisPackTranslation translation = IrisManifestBridge.build(
            det, Map.of(), files::get, false);
        ShaderPackManifest manifest = translation.manifest();
        assertEquals(2, manifest.passes().size());
        assertEquals("fx:1", manifest.passes().get(0).output());
        assertEquals("scene_color", manifest.passes().get(1).output());
        assertEquals(List.of("fx:0", "depthtex0"), manifest.passes().get(1).inputs());
        assertEquals(2, translation.translatedHlsl().size());
    }

    @Test
    void roundTripsSimpleFragmentShaderThroughShadercAndSpvcWhenAvailable() {
        Assumptions.assumeTrue(IrisSpvBridge.isAvailable(),
            "LWJGL shaderc/spvc native libraries are not available in this headless test JVM");
        String src = """
            #version 120
            uniform float frameTimeCounter;
            varying vec2 texcoord;
            void main() {
                gl_FragColor = vec4(texcoord, sin(frameTimeCounter), 1.0);
            }
            """;
        IrisGlslPreprocessor.PreprocessResult pre = IrisGlslPreprocessor.preprocess(
            "shaders/final.fsh", src, IrisGlslPreprocessor.Stage.FRAGMENT);
        IrisSpvBridge.TranslationResult tr = IrisSpvBridge.translate(
            "final", pre.source(), IrisGlslPreprocessor.Stage.FRAGMENT, pre.uniforms());
        assertTrue(tr.spirv().remaining() > 0);
        assertTrue(tr.hlsl().contains("frameTimeCounter"));
        assertTrue(tr.hlsl().contains("SV_Target"));
        assertFalse(tr.hlsl().contains("cbuffer IrisUniforms"));
    }
}
