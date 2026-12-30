package com.xgdt.dx12.shaderpack;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HlslIncludePreprocessorTest {
    @Test
    void expandsNestedRelativeIncludesWithLineDirectives() {
        Map<String, String> files = Map.of(
            "shaders/common/a.hlsli", "float a() { return 1.0; }",
            "shaders/composite/b.hlsli", "#include \"../common/a.hlsli\"\nfloat b() { return a(); }"
        );
        String entry = "shaders/composite/main.hlsl";
        String out = HlslIncludePreprocessor.expand(entry, "#include \"b.hlsli\"\nfloat m() { return b(); }", files::get);
        assertTrue(out.contains("#line 1 \"shaders/composite/main.hlsl\""));
        assertTrue(out.contains("#line 1 \"shaders/composite/b.hlsli\""));
        assertTrue(out.contains("#line 1 \"shaders/common/a.hlsli\""));
        assertTrue(out.contains("#line 2 \"shaders/composite/b.hlsli\""));
        assertTrue(out.contains("#line 2 \"shaders/composite/main.hlsl\""));
        assertTrue(out.contains("float a()"));
        assertTrue(out.contains("float b()"));
        assertTrue(out.contains("float m()"));
    }

    @Test
    void deduplicatesPragmaOnceAndStripsDirective() {
        Map<String, String> files = Map.of(
            "shaders/common/once.hlsli", "#pragma once\nstatic const float K = 1.0;",
            "shaders/composite/a.hlsli", "#include \"../common/once.hlsli\"\nfloat fa() { return K; }"
        );
        String src = "#include \"../common/once.hlsli\"\n#include \"a.hlsli\"";
        String out = HlslIncludePreprocessor.expand("shaders/composite/main.hlsl", src, files::get);
        assertEquals(1, countOccurrences(out, "static const float K = 1.0;"));
        assertFalse(out.contains("\n#pragma once"));
        assertTrue(out.contains("// pragma once"));
    }

    @Test
    void ignoresIncludesInsideComments() {
        Map<String, String> files = Map.of();
        String src = """
            // #include "missing_line.hlsli"
            /* #include "missing_inline.hlsli" */
            /*
             * #include "missing_block.hlsli"
             */
            float ok() { return 0.0; }
            """;
        String out = HlslIncludePreprocessor.expand("shaders/main.hlsl", src, files::get);
        assertTrue(out.contains("float ok()"));
        assertTrue(out.contains("// #include \"missing_line.hlsli\""));
    }

    @Test
    void rejectsCircularIncludes() {
        Map<String, String> files = Map.of(
            "shaders/a.hlsli", "#include \"b.hlsli\"",
            "shaders/b.hlsli", "#include \"a.hlsli\""
        );
        assertThrows(IllegalArgumentException.class, () ->
            HlslIncludePreprocessor.expand("shaders/a.hlsli", "#include \"b.hlsli\"", files::get));
    }

    @Test
    void rejectsDepthExceeded() {
        Map<String, String> files = new java.util.HashMap<>();
        for (int i = 0; i <= HlslIncludePreprocessor.MAX_INCLUDE_DEPTH + 1; i++) {
            files.put("shaders/d" + i + ".hlsli", "#include \"d" + (i + 1) + ".hlsli\"");
        }
        assertThrows(IllegalArgumentException.class, () ->
            HlslIncludePreprocessor.expand("shaders/d0.hlsli", "#include \"d1.hlsli\"", files::get));
    }

    @Test
    void rejectsEscapingRootAndUnsafePaths() {
        Map<String, String> files = Map.of();
        assertThrows(IllegalArgumentException.class, () ->
            HlslIncludePreprocessor.expand("shaders/composite/main.hlsl", "#include \"../../../secret.hlsl\"", files::get));
        assertThrows(IllegalArgumentException.class, () ->
            HlslIncludePreprocessor.expand("shaders/main.hlsl", "#include \"/etc/passwd\"", files::get));
        assertThrows(IllegalArgumentException.class, () ->
            HlslIncludePreprocessor.expand("shaders/main.hlsl", "#include \"C:\\Windows\\win.ini\"", files::get));
        assertThrows(IllegalArgumentException.class, () ->
            HlslIncludePreprocessor.expand("shaders/main.hlsl", "#include <stdio.h>", files::get));
        assertThrows(IllegalArgumentException.class, () ->
            HlslIncludePreprocessor.expand("shaders/main.hlsl", "#include \"a\0b.hlsli\"", files::get));
        assertThrows(IllegalArgumentException.class, () ->
            HlslIncludePreprocessor.expand("shaders/main.hlsl", "#include \"\"", files::get));
    }

    @Test
    void rejectsExpandedSizeOverLimit() {
        String big = "a".repeat(512 * 1024);
        Map<String, String> files = Map.of("shaders/big.hlsli", big);
        String src = "#include \"big.hlsli\"\n".repeat(5);
        assertThrows(IllegalArgumentException.class, () ->
            HlslIncludePreprocessor.expand("shaders/main.hlsl", src, files::get));
    }

    @Test
    void readsEachIncludeOnlyOncePerInclusion() {
        Map<String, String> files = Map.of(
            "shaders/common/once.hlsli", "#pragma once\nfloat helper() { return 1.0; }",
            "shaders/common/plain.hlsli", "float plain() { return 2.0; }"
        );
        Map<String, Integer> reads = new java.util.HashMap<>();
        String out = HlslIncludePreprocessor.expand("shaders/composite/main.hlsl",
            "#include \"../common/once.hlsli\"\n#include \"../common/plain.hlsli\"",
            path -> {
                reads.merge(path, 1, Integer::sum);
                return files.get(path);
            });
        assertTrue(out.contains("float helper()"));
        assertTrue(out.contains("float plain()"));
        assertEquals(1, reads.get("shaders/common/once.hlsli"));
        assertEquals(1, reads.get("shaders/common/plain.hlsli"));
    }

    @Test
    void expandsStormBreakSkyShaderCleanly() throws Exception {
        Path packRoot = Path.of("..", "shaderpacks", "StormBreak");
        Assumptions.assumeTrue(Files.isDirectory(packRoot), "StormBreak pack not present");
        try (ShaderPack pack = ShaderPack.open(packRoot)) {
            String entry = "shaders/composite/sky.hlsl";
            String src = pack.readText(entry);
            String expanded = HlslIncludePreprocessor.expand(pack, entry, src);
            assertTrue(expanded.contains("float4 main(VSOutput input)"));
            assertTrue(expanded.contains("float4 hcRealisticCloud("));
            assertTrue(expanded.contains("float3 godRayBeam("));
            assertTrue(expanded.contains("float fbm4("));
            assertFalse(expanded.contains("\n#include \""));
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
