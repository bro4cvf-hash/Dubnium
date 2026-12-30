package com.xgdt.dx12.shaderpack.iris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class IrisCanonicalUboTest {
    private static final Path FXC_EXE = Path.of(
        "C:\\Program Files (x86)\\Windows Kits\\10\\bin\\10.0.26100.0\\x64\\fxc.exe");

    @Test
    void fieldOffsetsMatchStd140AndCustomUniformsStartAt1056() {
        int cursor = 0;
        for (IrisUniformLayout.Field f : IrisUniformLayout.FIELDS) {
            int align = switch (f.glslType()) {
                case "mat4", "vec4", "vec3" -> 16;
                case "ivec2", "vec2" -> 8;
                default -> 4;
            };
            cursor = (cursor + align - 1) & ~(align - 1);
            assertEquals(cursor, f.offsetBytes(), "std140 offset mismatch for " + f.name());
            cursor += f.sizeBytes();
        }
        int customOffset = (cursor + 15) & ~15;
        assertEquals(1056, customOffset);
        assertEquals(IrisUniformLayout.CUSTOM_UNIFORMS_OFFSET, customOffset);
        int totalBytes = customOffset + IrisUniformLayout.CUSTOM_UNIFORM_SLOTS * 16;
        assertEquals(2080, totalBytes);
        assertTrue(IrisUniformLayout.UBO_SLOT_BYTES >= totalBytes);
        assertEquals(2304, IrisUniformLayout.UBO_SLOT_BYTES);
    }

    @Test
    void buildFullEmitsCanonicalIrisUniformsAndCompilesWithFxc() throws Exception {
        Assumptions.assumeTrue(IrisSpvBridge.isAvailable(),
            "LWJGL shaderc/spvc native libraries unavailable");

        String finalFsh = """
            #version 120
            uniform float viewWidth;
            uniform mat4 gbufferProjectionInverse;
            uniform vec3 cameraPosition;
            uniform vec3 sunPosition;
            uniform float myPulse;
            uniform float unknownLocal;
            varying vec2 texcoord;
            void main() {
                vec4 viewPos = gbufferProjectionInverse * vec4(texcoord, 0.5, 1.0);
                float c = viewWidth * 0.001 + cameraPosition.y * 0.01
                    + sunPosition.y * 0.001 + myPulse + unknownLocal + viewPos.x;
                gl_FragColor = vec4(c, viewPos.y, myPulse, 1.0);
            }
            """;
        String propsText = "uniform.float.myPulse = sin(frameTimeCounter)\n";
        Map<String, String> files = Map.of(
            "shaders/final.fsh", finalFsh,
            "shaders/shaders.properties", propsText
        );
        IrisShaderPackDetector.StageEntry finalStage = new IrisShaderPackDetector.StageEntry(
            "final", "final", 0, "", "shaders/final.fsh", null, null, null);
        IrisShaderPackDetector.DimensionStages stages = new IrisShaderPackDetector.DimensionStages(
            0, List.of(), List.of(), List.of(), List.of(), List.of(),
            List.of(), List.of(), finalStage, Map.of("final.fsh", "shaders/final.fsh"));
        IrisPropertiesParser.PropertiesData props = IrisPropertiesParser.parse(propsText);

        IrisManifestBridge.FullTranslation full = IrisManifestBridge.buildFull(
            stages, props, Map.of(), files::get, true);

        assertEquals(0, full.warnings().size(), "Unexpected warnings: " + full.warnings());
        assertEquals(Integer.valueOf(0), full.packData().customUniformSlots().get("myPulse"));

        String hlsl = full.translatedHlsl().get("shaders/iris_generated/final.hlsl");
        assertTrue(hlsl != null && !hlsl.isEmpty(), "Missing translated final.hlsl");
        assertTrue(hlsl.contains("cbuffer IrisUniforms : register(b0)"),
            "Expected canonical IrisUniforms : register(b0), got:\n" + hlsl);
        assertFalse(hlsl.contains("cbuffer ShaderPackUniforms"),
            "Must NOT rewrite to v1 ShaderPackUniforms:\n" + hlsl);
        assertTrue(hlsl.contains("row_major float4x4 "),
            "Expected row_major float4x4 matching JOML column-major bytes:\n" + hlsl);
        assertTrue(hlsl.contains("mul(float4("),
            "Expected mul(vec, row_major_mat) matching GLSL mat4 * vec4:\n" + hlsl);

        // Verify packoffset registers match IrisUniformWriter byte offsets (offset / 16 = c-register).
        // shaderc perf mode strips OpName to _N_m<idx> matching IrisUniformLayout.FIELDS order.
        assertPackOffsetByIndex(hlsl, 3, 192 / 16, "");   // gbufferProjectionInverse
        assertPackOffsetByIndex(hlsl, 12, 768 / 16, "");  // sunPosition
        assertPackOffsetByIndex(hlsl, 20, 832 / 16, "");  // cameraPosition
        assertPackOffsetByIndex(hlsl, 29, 912 / 16, "");  // viewWidth
        assertPackOffsetByIndex(hlsl, 62, 1056 / 16, ""); // customUniforms[64]

        System.out.println("[IrisCanonicalUboTest] Generated HLSL:\n" + hlsl);

        if (Files.isRegularFile(FXC_EXE)) {
            Path tmpDir = Files.createTempDirectory("dx12-iris-ubo-fxc-");
            try {
                Path in = tmpDir.resolve("final.hlsl");
                Path out = tmpDir.resolve("final.dxbc");
                Files.writeString(in, hlsl, StandardCharsets.UTF_8);
                Process p = new ProcessBuilder(
                    FXC_EXE.toString(), "/nologo", "/T", "ps_5_1", "/E", "main",
                    "/Fo", out.toString(), in.toString())
                    .redirectErrorStream(true).start();
                String fxcOut = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(p.waitFor(30, TimeUnit.SECONDS), "fxc.exe timed out");
                assertEquals(0, p.exitValue(), "fxc.exe failed:\n" + fxcOut + "\nHLSL:\n" + hlsl);
            } finally {
                try (var s = Files.walk(tmpDir)) {
                    s.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                        try { Files.deleteIfExists(path); } catch (Exception ignored) {}
                    });
                }
            }
        }
    }

    private static void assertPackOffsetByIndex(String hlsl, int fieldIndex, int expectedReg, String expectedComp) {
        Pattern p = Pattern.compile(
            "\\b_\\d+_m" + fieldIndex + "(?:\\[\\d+])?\\s*:\\s*packoffset\\(\\s*c(\\d+)(\\.[xyzw]+)?\\s*\\)");
        Matcher m = p.matcher(hlsl);
        assertTrue(m.find(), "Missing packoffset for field index " + fieldIndex + " in:\n" + hlsl);
        assertEquals(expectedReg, Integer.parseInt(m.group(1)),
            "Register mismatch for field index " + fieldIndex + " in:\n" + hlsl);
        if (!expectedComp.isEmpty()) {
            assertEquals(expectedComp, m.group(2) == null ? "" : m.group(2));
        }
    }
}
