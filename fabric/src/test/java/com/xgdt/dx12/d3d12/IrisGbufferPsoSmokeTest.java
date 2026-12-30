package com.xgdt.dx12.d3d12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.shaderpack.ShaderPack;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Real native D3D12 PSO smoke test for Iris {@code gbuffers_*} programs across all 5 Modrinth packs. */
public class IrisGbufferPsoSmokeTest {

    private static final List<String> PACKS = List.of(
        "MakeUp-UltraFast-9.6c.zip", "BSL_v10.1.10.zip", "ComplementaryReimagined_r5.10.1.zip",
        "Solas Shader V3.10.zip", "photon_v1.4.zip");
    private static final List<String> CORE_GBUFFERS = List.of(
        "gbuffers_terrain", "gbuffers_terrain_solid", "gbuffers_entities", "gbuffers_block",
        "gbuffers_water", "gbuffers_clouds", "gbuffers_skybasic", "gbuffers_basic");
    private static final Pattern OUT_STRUCT_PAT =
        Pattern.compile("struct\\s+SPIRV_Cross_Output\\s*\\{([^}]*)\\}\\s*;");
    private static final Pattern SV_TARGET_PAT = Pattern.compile("SV_Target([0-7])\\b");

    @Test
    void testRemapFragmentTargetsNoDuplicates() throws Exception {
        Class<?> tgt = Class.forName("com.xgdt.dx12.dx12.IrisGbufferTargets");
        Method remap = tgt.getDeclaredMethod("remapFragmentTargets", String.class, int[].class, int[].class);
        remap.setAccessible(true);
        Method hlslMethod = Class.forName("com.xgdt.dx12.dx12.IrisGbufferTargets$RemappedFragment")
            .getDeclaredMethod("hlsl");
        hlslMethod.setAccessible(true);

        String fourOut = "struct SPIRV_Cross_Output\n{\n"
            + "    float4 _0 : SV_Target0;\n    float4 _1 : SV_Target1;\n"
            + "    float4 _2 : SV_Target2;\n    float4 _3 : SV_Target3;\n};\n"
            + "SPIRV_Cross_Output main() { SPIRV_Cross_Output stage_output;\n"
            + "    stage_output._0 = 0; stage_output._1 = 0; stage_output._2 = 0; stage_output._3 = 0;\n"
            + "    return stage_output; }\n";
        String sixOut = "struct SPIRV_Cross_Output\n{\n"
            + "    float4 _0 : SV_Target0;\n    float4 _1 : SV_Target1;\n"
            + "    float4 _2 : SV_Target2;\n    float4 _3 : SV_Target3;\n"
            + "    float4 _4 : SV_Target4;\n    float4 _5 : SV_Target5;\n};\n"
            + "SPIRV_Cross_Output main() { SPIRV_Cross_Output stage_output;\n"
            + "    stage_output._0 = 0; stage_output._1 = 0; stage_output._2 = 0;\n"
            + "    stage_output._3 = 0; stage_output._4 = 0; stage_output._5 = 0;\n"
            + "    return stage_output; }\n";

        assertUniqueTargets(hlslMethod, remap, fourOut, new int[] {0, 3, 6, 7}, new int[] {0, 1, 3}, "BSL terrain trunc");
        assertUniqueTargets(hlslMethod, remap, sixOut, new int[] {0, 1, 3, 8, 6, 7}, new int[] {0, 1, 3, 6, 7, 8}, "BSL water");
        assertUniqueTargets(hlslMethod, remap, fourOut, new int[] {0, 3, 6, 7}, new int[] {0, 1, 3, 6, 7, 8}, "BSL entities");
        assertUniqueTargets(hlslMethod, remap, fourOut, new int[] {1, 4, 2}, new int[] {1, 2, 4, 7}, "MakeUp terrain");
        assertUniqueTargets(hlslMethod, remap, fourOut, new int[] {1, 4, 2}, new int[] {1, 2, 4, 7}, "MakeUp entities");
        assertUniqueTargets(hlslMethod, remap, sixOut, new int[] {0, 3, 6, 4, 8}, new int[] {0, 3, 4, 6, 8, 12, 13}, "Comp water");
        assertUniqueTargets(hlslMethod, remap, fourOut, new int[] {0, 3, 6}, new int[] {0, 3, 4, 6, 12, 13}, "Comp block");
        assertUniqueTargets(hlslMethod, remap, fourOut, new int[] {1}, new int[] {0, 1, 2, 3, 13}, "Photon terrain[1]");
        assertUniqueTargets(hlslMethod, remap, fourOut, new int[] {1, 2}, new int[] {0, 1, 2, 3, 13}, "Photon terrain[1,2]");
        assertUniqueTargets(hlslMethod, remap, fourOut, new int[] {3, 13}, new int[] {0, 1, 2, 3, 13}, "Photon water");
    }

    private static void assertUniqueTargets(Method hlslMethod, Method remap, String src,
                                            int[] dbs, int[] union, String label) throws Exception {
        Object res = remap.invoke(null, src, dbs, union);
        String out = (String) hlslMethod.invoke(res);
        Matcher sm = OUT_STRUCT_PAT.matcher(out);
        assertTrue(sm.find(), label + ": missing SPIRV_Cross_Output");
        Matcher tm = SV_TARGET_PAT.matcher(sm.group(1));
        Set<Integer> seen = new HashSet<>();
        while (tm.find()) {
            int slot = tm.group(1).charAt(0) - '0';
            assertTrue(seen.add(slot), label + ": duplicate SV_Target" + slot + " in:\n" + sm.group(1));
        }
        assertTrue(!seen.isEmpty(), label + ": expected at least one surviving SV_Target");
    }

    @Test
    void testVsAttrsAndFsSamplersAnnotations() throws Exception {
        Class<?> tgt = Class.forName("com.xgdt.dx12.dx12.IrisGbufferTargets");
        Method parseVs = tgt.getDeclaredMethod("parseVsAttrs", String.class);
        Method parseFs = tgt.getDeclaredMethod("parseFsSamplers", String.class);
        parseVs.setAccessible(true);
        parseFs.setAccessible(true);

        String vs = "// DX12_VS_ATTRS: 0=position,1=uv0,2=uv2,4=color,5=normal\n"
            + "cbuffer IrisUniforms : register(b0) { float3 _cam : packoffset(c52); };\n"
            + "struct SPIRV_Cross_Input {\n"
            + "    float3 _942 : TEXCOORD0;\n"
            + "    float4 _783 : TEXCOORD4;\n"
            + "    float3 _777 : TEXCOORD5;\n"
            + "};\n"
            + "struct SPIRV_Cross_Output { float4 gl_Position : SV_Position; float4 c : TEXCOORD0; float3 n : TEXCOORD1; };\n"
            + "SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input) {\n"
            + "    SPIRV_Cross_Output stage_output = (SPIRV_Cross_Output)0;\n"
            + "    stage_output.gl_Position = float4(stage_input._942, 1.0);\n"
            + "    stage_output.c = stage_input._783;\n"
            + "    stage_output.n = stage_input._777;\n"
            + "    return stage_output;\n"
            + "}\n";
        String fs = "// DX12_FS_SAMPLERS: 0=gtexture,1=lightmap,7=shadowtex0\n"
            + "Texture2D<float4> _t0 : register(t0); SamplerState _s0 : register(s0);\n"
            + "Texture2D<float4> _t1 : register(t1); SamplerState _s1 : register(s1);\n"
            + "Texture2D<float4> _t7 : register(t7); SamplerState _s7 : register(s7);\n"
            + "struct SPIRV_Cross_Output { float4 c : SV_Target0; };\n"
            + "SPIRV_Cross_Output main() { SPIRV_Cross_Output o; o.c = float4(1,1,1,1); return o; }\n";

        assertEquals(Map.of(0, "position", 1, "uv0", 2, "uv2", 4, "color", 5, "normal"), parseVs.invoke(null, vs));
        assertEquals(Map.of(0, "gtexture", 1, "lightmap", 7, "shadowtex0"), parseFs.invoke(null, fs));

        Class<?> viClass = Class.forName("com.xgdt.dx12.dx12.Dx12CompiledRenderPipeline$VariantInputs");
        Class<?> adapterClass = Class.forName("com.xgdt.dx12.dx12.IrisGbufferVsAdapter");
        Method buildOverride = adapterClass.getDeclaredMethod("buildOverridePipeline",
            viClass, String.class, String.class, int[].class, int[].class, int[].class);
        buildOverride.setAccessible(true);
        Object adapted = buildOverride.invoke(null, createBlockVariantInputs(viClass), vs, fs,
            new int[] {GpuFormat.RGBA16_FLOAT.ordinal()}, new int[] {0}, new int[] {0});
        Method descM = adapted.getClass().getDeclaredMethod("desc");
        descM.setAccessible(true);
        ByteBuffer desc = (ByteBuffer) descM.invoke(adapted);
        desc.order(ByteOrder.LITTLE_ENDIAN);
        int vsLen = desc.getInt(0);
        byte[] vsBytes = new byte[vsLen];
        desc.position(4);
        desc.get(vsBytes);
        String adaptedVs = new String(vsBytes, StandardCharsets.UTF_8);
        assertTrue(adaptedVs.contains("stage_input.dx12_in_0") && adaptedVs.contains("_dx12_chunkPos"),
            "Expected _942 mapped to POSITION + ChunkSection offset:\n" + adaptedVs);
        assertTrue(adaptedVs.contains("stage_input.dx12_in_1"), "Expected _783 color mapped to RGBA8_UNORM location 1:\n" + adaptedVs);
        assertTrue(adaptedVs.contains("float3(0.0,1.0,0.0)"), "Expected _777 normal default (no NaN 0):\n" + adaptedVs);

        Method bindingsM = adapted.getClass().getDeclaredMethod("bindings");
        bindingsM.setAccessible(true);
        Object bindings = bindingsM.invoke(adapted);
        Method s0m = bindings.getClass().getDeclaredMethod("sampler0Regs");
        Method s2m = bindings.getClass().getDeclaredMethod("sampler2Regs");
        s0m.setAccessible(true); s2m.setAccessible(true);
        assertEquals(Set.of(0), s0m.invoke(bindings));
        assertEquals(Set.of(1), s2m.invoke(bindings));
    }

    @Test
    void testAllFiveIrisPacksCreateGbufferPsos() throws Exception {
        Path packsDir = Path.of("run", "shaderpacks");
        Assumptions.assumeTrue(Files.isDirectory(packsDir), "shaderpacks dir missing: " + packsDir.toAbsolutePath());

        Class<?> viClass = Class.forName("com.xgdt.dx12.dx12.Dx12CompiledRenderPipeline$VariantInputs");
        Class<?> adapterClass = Class.forName("com.xgdt.dx12.dx12.IrisGbufferVsAdapter");
        Method buildOverride = adapterClass.getDeclaredMethod("buildOverridePipeline",
            viClass, String.class, String.class, int[].class, int[].class, int[].class);
        buildOverride.setAccessible(true);
        Class<?> adaptedClass = Class.forName("com.xgdt.dx12.dx12.IrisGbufferVsAdapter$AdaptedPipeline");
        Method descMethod = adaptedClass.getDeclaredMethod("desc");
        descMethod.setAccessible(true);
        Class<?> tgtClass = Class.forName("com.xgdt.dx12.dx12.IrisGbufferTargets");
        Method indexMethod = tgtClass.getDeclaredMethod("indexPackGbuffers",
            ShaderPack.class, Map.class, Map.class, Map.class);
        indexMethod.setAccessible(true);
        Method unionMethod = tgtClass.getDeclaredMethod("computeUnionTargets", Map.class, int.class);
        unionMethod.setAccessible(true);
        Method maxReqMethod = tgtClass.getDeclaredMethod("maxRequiredTargets", Map.class);
        maxReqMethod.setAccessible(true);

        Object inputs = createBlockVariantInputs(viClass);
        int rgba16f = GpuFormat.RGBA16_FLOAT.ordinal();

        int totalOk = 0, totalFail = 0;
        StringBuilder failures = new StringBuilder();

        for (String zipName : PACKS) {
            Path zipPath = packsDir.resolve(zipName);
            Assumptions.assumeTrue(Files.isRegularFile(zipPath), "Missing pack: " + zipPath.toAbsolutePath());
            int packOk = 0, packFail = 0;
            try (ShaderPack pack = ShaderPack.open(zipPath)) {
                assertNotNull(pack.irisData(), zipName + " irisData is null");
                Map<String, String> frags = new HashMap<>(), verts = new HashMap<>();
                Map<String, int[]> drawBuffers = new HashMap<>();
                indexMethod.invoke(null, pack, frags, verts, drawBuffers);
                int allocated = Math.min(20, Math.max(pack.manifest().intermediateCount(), (int) maxReqMethod.invoke(null, drawBuffers)));
                int[] unionTargets = (int[]) unionMethod.invoke(null, drawBuffers, allocated);
                int[] rtvFormats = new int[Math.max(1, unionTargets.length)];
                Arrays.fill(rtvFormats, rgba16f);
                System.out.printf("[iris-gbuf-pso] %s: alloc=%d union=%s%n", zipName, allocated, Arrays.toString(unionTargets));

                for (String prog : CORE_GBUFFERS) {
                    String fs = frags.get(prog);
                    if (fs == null || fs.isEmpty()) continue;
                    String vs = verts.getOrDefault(prog, minimalVsFallback());
                    int[] progDbs = drawBuffers.get(prog);

                    long handle = 0L;
                    String err = null;
                    try {
                        Object adapted = buildOverride.invoke(null, inputs, vs, fs, rtvFormats, progDbs, unionTargets);
                        ByteBuffer desc = (ByteBuffer) descMethod.invoke(adapted);
                        if (desc == null) err = "adapted desc is null";
                        else handle = Dx12Native.dx12CreateGraphicsPipeline(desc);
                    } catch (Throwable t) {
                        err = (t.getCause() != null ? t.getCause() : t).toString();
                    }
                    if (handle != 0L && err == null) {
                        packOk++; totalOk++;
                        Dx12Native.dx12DestroyPipeline(handle);
                        System.out.printf("[iris-gbuf-pso] OK   %s/%s db=%s%n", zipName, prog, Arrays.toString(progDbs));
                    } else {
                        packFail++; totalFail++;
                        String msg = zipName + "/" + prog + " db=" + Arrays.toString(progDbs) + ": " + (err != null ? err : "handle=0");
                        failures.append("  FAIL ").append(msg).append('\n');
                        System.out.println("[iris-gbuf-pso] FAIL " + msg);
                    }
                }
            }
            System.out.printf("[iris-gbuf-pso] %s: ok=%d fail=%d%n", zipName, packOk, packFail);
        }

        System.out.printf("[iris-gbuf-pso] TOTAL: ok=%d fail=%d%n", totalOk, totalFail);
        assertTrue(totalOk > 0, "Expected at least one Iris gbuffer PSO created");
        assertEquals(0, totalFail, "Iris gbuffer native PSO failures:\n" + failures);
    }

    private static Object createBlockVariantInputs(Class<?> viClass) throws Exception {
        Constructor<?> ctor = viClass.getDeclaredConstructor(
            String.class, String.class, String.class, List.class, List.class,
            DepthStencilState.class, PrimitiveTopology.class, boolean.class, PolygonMode.class,
            List.class, List.class, List.class, int.class, int.class);
        ctor.setAccessible(true);
        List<String> semantics = List.of("POSITION", "TEXCOORD0", "TEXCOORD1", "TEXCOORD2");
        List<ColorTargetState> colorTargets = List.of(
            new ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL));
        List<BackendRenderPipeline.CreateInfo.VertexBuffer> vbs = List.of(
            new BackendRenderPipeline.CreateInfo.VertexBuffer(0, 28, 0));
        List<BackendRenderPipeline.CreateInfo.AttribBinding> attribs = List.of(
            new BackendRenderPipeline.CreateInfo.AttribBinding(0, 0, 0, GpuFormat.RGB32_FLOAT),
            new BackendRenderPipeline.CreateInfo.AttribBinding(0, 1, 12, GpuFormat.RGBA8_UNORM),
            new BackendRenderPipeline.CreateInfo.AttribBinding(0, 2, 16, GpuFormat.RG32_FLOAT),
            new BackendRenderPipeline.CreateInfo.AttribBinding(0, 3, 24, GpuFormat.RG16_SINT));
        List<BindGroupLayout.UniformDescription> uniforms = List.of(
            new BindGroupLayout.UniformDescription("ChunkSection", UniformType.UNIFORM_BUFFER),
            new BindGroupLayout.UniformDescription("Sampler0", UniformType.COMBINED_IMAGE_SAMPLER),
            new BindGroupLayout.UniformDescription("Sampler2", UniformType.COMBINED_IMAGE_SAMPLER));
        return ctor.newInstance(
            "minecraft:pipeline/terrain", minimalVsFallback(), minimalPsFallback(),
            semantics, colorTargets, DepthStencilState.DEFAULT, PrimitiveTopology.TRIANGLES,
            true, PolygonMode.FILL, vbs, attribs, uniforms, 0, -1);
    }

    private static String readOrNull(ShaderPack pack, String path) { try { return pack.readText(path); } catch (Exception ignored) { return null; } }
    private static String minimalVsFallback() {
        return "struct SPIRV_Cross_Input { float3 pos : POSITION; };\nstruct SPIRV_Cross_Output { float4 gl_Position : SV_Position; };\n"
            + "SPIRV_Cross_Output main(SPIRV_Cross_Input stage_input) { SPIRV_Cross_Output stage_output = (SPIRV_Cross_Output)0; stage_output.gl_Position = float4(stage_input.pos, 1.0); return stage_output; }\n";
    }
    private static String minimalPsFallback() { return "struct SPIRV_Cross_Output { float4 c : SV_Target0; };\nSPIRV_Cross_Output main() { SPIRV_Cross_Output o; o.c = float4(1,1,1,1); return o; }\n"; }
}
