package com.xgdt.dx12.shaderpack.iris;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class IrisPropertiesAndDetectorTest {
    private static final List<String> REAL_PACKS = List.of(
        "MakeUp-UltraFast-9.6c.zip",
        "BSL_v10.1.10.zip",
        "ComplementaryReimagined_r5.10.1.zip",
        "Solas Shader V3.10.zip",
        "photon_v1.4.zip"
    );

    @Test
    void resolvesWorldDimensionOverridesWithRootFallback() {
        List<String> entries = List.of(
            "shaders/composite.fsh",
            "shaders/final.fsh",
            "shaders/world0/deferred4_a.csh",
            "shaders/world0/setup.csh",
            "shaders/world0/shadowcomp.csh",
            "shaders/world0/composite.fsh",
            "shaders/world-1/final.fsh"
        );
        IrisShaderPackDetector.DimensionStages ow = IrisShaderPackDetector.detectDimensionStages(entries, 0);
        assertEquals("shaders/world0/composite.fsh", ow.compositePasses().get(0).fragmentPath());
        assertEquals("shaders/final.fsh", ow.finalPass().fragmentPath());
        assertEquals(1, ow.setupPasses().size());
        assertEquals(1, ow.shadowCompPasses().size());
        assertEquals(1, ow.deferredPasses().size());
        assertTrue(ow.deferredPasses().get(0).isCompute());
        assertEquals("shaders/world0/deferred4_a.csh", ow.deferredPasses().get(0).computePath());

        IrisShaderPackDetector.DimensionStages nether = IrisShaderPackDetector.detectDimensionStages(entries, -1);
        assertEquals("shaders/world-1/final.fsh", nether.finalPass().fragmentPath());
        assertEquals("shaders/composite.fsh", nether.compositePasses().get(0).fragmentPath());
        assertTrue(nether.setupPasses().isEmpty());
    }

    @Test
    void parsesPropertiesConditionalsAndAllDirectives() {
        String props = """
            #if defined(ENABLE_BLOOM) && QUALITY >= 2
            program.composite1.enabled = true
            #else
            program.composite1.enabled = false
            #endif
            texture.noise = tex/noise.png
            texture.deferred.depthtex0 = image/scattering.dat TEXTURE_3D RGB16F 32 64 32
            size.buffer.colortex4 = 0.5 0.5
            blend.gbuffers_water = SRC_ALPHA ONE_MINUS_SRC_ALPHA ONE ONE_MINUS_SRC_ALPHA
            alphaTest.gbuffers_terrain = GREATER 0.1
            flip.composite1.colortex6 = true
            separateAo = true
            profile.HIGH = SHADOW_QUALITY=2
            sliders = BLOOM DOF
            variable.float.half = 0.5
            uniform.float.outVal = half * 2.0
            """;
        IrisPropertiesParser.PropertiesData disabled = IrisPropertiesParser.parse(props, Map.of("QUALITY", "1"));
        assertFalse(disabled.isProgramEnabled("composite1", k -> 0f));

        IrisPropertiesParser.PropertiesData enabled = IrisPropertiesParser.parse(
            props, Map.of("ENABLE_BLOOM", "true", "QUALITY", "2"));
        assertTrue(enabled.isProgramEnabled("composite1", k -> 0f));
        assertEquals(2, enabled.textures().size());
        assertEquals("image/scattering.dat", enabled.textures().get(1).path());
        assertEquals("0.5", enabled.bufferSizes().get("colortex4").xToken());
        assertTrue(enabled.blendStates().get("gbuffers_water").enabled());
        assertEquals(0.1f, enabled.alphaTests().get("gbuffers_terrain").reference(), 1e-5f);
        assertTrue(enabled.flips().get("composite1.colortex6"));
        assertTrue(enabled.flags().get("separateAo"));
        assertEquals(List.of("BLOOM", "DOF"), enabled.sliders());
        assertEquals(2, enabled.declarations().size());
    }

    @Test
    void scansGlslConstAndCommentDirectives() {
        String glsl = """
            const int colortex0Format = RGBA16F;
            /* colortex2Format:R11F_G11F_B10F */
            const bool colortex1Clear = false;
            const vec4 colortex1ClearColor = vec4(0.1, 0.2, 0.3, 1.0);
            const int shadowMapResolution = 2048;
            const float shadowDistance = 128.0;
            const float sunPathRotation = -40.0;
            const int noiseTextureResolution = 256;
            const bool generateShadowMipmap = true;
            const bool colortex3MipmapEnabled = true;
            """;
        IrisDirectiveScanner.ScanResult r = IrisDirectiveScanner.scan(glsl);
        assertEquals("RGBA16F", r.colortexFormats().get(0));
        assertEquals("R11F_G11F_B10F", r.colortexFormats().get(2));
        assertEquals(Boolean.FALSE, r.colortexClear().get(1));
        assertEquals(0.2f, r.colortexClearColors().get(1)[1], 1e-5f);
        assertEquals(2048, r.shadowMapResolution());
        assertEquals(128.0f, r.shadowDistance(), 1e-5f);
        assertEquals(-40.0f, r.sunPathRotation(), 1e-5f);
        assertEquals(256, r.noiseTextureResolution());
        assertEquals(Boolean.TRUE, r.generateShadowMipmap());
        assertEquals(Boolean.TRUE, r.colortexMipmaps().get(3));
    }

    @Test
    void evaluatesChainedIfSmoothVecSwizzleAndMatrixAccess() {
        Map<String, Float> vars = Map.of(
            "x", 2.0f,
            "cameraPosition.y", 64.0f,
            "gbufferProjection.0.0", 1.732f
        );
        IrisExpressionEvaluator.VarLookup lk = name -> vars.getOrDefault(name, 0f);
        IrisExpressionEvaluator.SmoothState sm = new IrisExpressionEvaluator.SmoothState();

        assertEquals(20f, IrisExpressionEvaluator.compile("if(x == 1, 10, x == 2, 20, 30)").evalScalar(lk), 1e-4f);
        assertEquals(1f, IrisExpressionEvaluator.compile("in(x, 1, 2, 3)").evalScalar(lk), 1e-4f);
        assertEquals(64f, IrisExpressionEvaluator.compile("cameraPosition.y").evalScalar(lk), 1e-4f);
        assertEquals(1.732f, IrisExpressionEvaluator.compile("gbufferProjection.0.0").evalScalar(lk), 1e-4f);
        assertEquals(1.732f, IrisExpressionEvaluator.compile("gbufferProjection[0][0]").evalScalar(lk), 1e-4f);
        assertEquals(0.25f, IrisExpressionEvaluator.compile("frac(1.25)").evalScalar(lk), 1e-4f);
        assertEquals(3f, IrisExpressionEvaluator.compile("vec3(1, 2, 3).z").evalScalar(lk), 1e-4f);

        IrisExpressionEvaluator.Expr smExpr = IrisExpressionEvaluator.compile("smooth(1, x, 1.0, 1.0)");
        float s0 = smExpr.evalVec4(lk, sm, 0.1f)[0];
        assertEquals(2.0f, s0, 1e-4f);
        IrisExpressionEvaluator.Expr sm3 = IrisExpressionEvaluator.compile("smooth(x, 0.5, 0.5)");
        assertEquals(2.0f, sm3.evalVec4(lk, sm, 0.1f)[0], 1e-4f);
        // Unknown identifiers must not throw
        assertEquals(0f, IrisExpressionEvaluator.compile("nonExistentFoo + 0").evalScalar(lk), 1e-4f);
    }

    @Test
    void detectsAndEvaluatesAllFiveRealModrinthPacksIfPresent() throws Exception {
        Path spDir = Path.of("run/shaderpacks");
        if (!Files.isDirectory(spDir)) {
            return;
        }
        int tested = 0;
        for (String name : REAL_PACKS) {
            Path zipPath = spDir.resolve(name);
            if (!Files.exists(zipPath)) {
                continue;
            }
            tested++;
            IrisShaderPackDetector.DetectionResult det = IrisShaderPackDetector.detect(zipPath, 0);
            assertTrue(det.isIrisPack(), name + " should be detected as Iris pack");
            assertFalse(det.passes().isEmpty(), name + " should have Overworld post-process passes");

            try (ZipFile zf = new ZipFile(zipPath.toFile())) {
                ZipEntry pe = zf.getEntry("shaders/shaders.properties");
                assertNotNull(pe, name + " should contain shaders/shaders.properties");
                String propsText;
                try (var in = zf.getInputStream(pe)) {
                    propsText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                IrisPropertiesParser.PropertiesData pd = IrisPropertiesParser.parse(propsText);
                assertFalse(pd.declarations().isEmpty(), name + " should declare variable/uniform expressions");

                Map<String, Float> env = new HashMap<>();
                env.put("viewWidth", 1920f);
                env.put("viewHeight", 1080f);
                env.put("sunAngle", 0.25f);
                env.put("frameCounter", 10f);
                env.put("worldTime", 6000f);
                IrisExpressionEvaluator.SmoothState sm = new IrisExpressionEvaluator.SmoothState();
                IrisExpressionEvaluator.VarLookup lk = k -> env.getOrDefault(k, 0f);
                for (IrisPropertiesParser.CustomDecl d : pd.declarations()) {
                    float[] val = IrisExpressionEvaluator.compile(d.expression()).evalVec4(lk, sm, 0.016f);
                    assertFalse(Float.isNaN(val[0]) && Float.isInfinite(val[0]), name + " invalid decl: " + d.name());
                    env.put(d.name(), Float.isFinite(val[0]) ? val[0] : 0f);
                }
            }
        }
        assertEquals(REAL_PACKS.size(), tested, "Expected all 5 downloaded Modrinth packs in run/shaderpacks/");
    }
}
