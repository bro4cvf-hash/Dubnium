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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Real native D3D12 PSO smoke test for Iris {@code gbuffers_*} programs across all 5 Modrinth packs. */
public class IrisGbufferPsoSmokeTest {

    private static final List<String> PACKS = List.of(
        "MakeUp-UltraFast-9.6c.zip", "BSL_v10.1.10.zip", "ComplementaryReimagined_r5.10.1.zip",
        "Solas Shader V3.10.zip", "photon_v1.4.zip");
    private static final List<String> CORE_GBUFFERS = List.of(
        "gbuffers_terrain", "gbuffers_skybasic", "gbuffers_water",
        "gbuffers_entities", "gbuffers_clouds", "gbuffers_basic");

    @Test
    void testAllFiveIrisPacksCreateGbufferPsos() throws Exception {
        Path packsDir = Path.of("run", "shaderpacks");
        Assumptions.assumeTrue(Files.isDirectory(packsDir), "shaderpacks dir missing: " + packsDir.toAbsolutePath());

        Class<?> viClass = Class.forName("com.xgdt.dx12.dx12.Dx12CompiledRenderPipeline$VariantInputs");
        Class<?> adapterClass = Class.forName("com.xgdt.dx12.dx12.IrisGbufferVsAdapter");
        Method buildOverride = adapterClass.getDeclaredMethod("buildOverridePipeline",
            viClass, String.class, String.class, int[].class);
        buildOverride.setAccessible(true);
        Class<?> adaptedClass = Class.forName("com.xgdt.dx12.dx12.IrisGbufferVsAdapter$AdaptedPipeline");
        Method descMethod = adaptedClass.getDeclaredMethod("desc");
        descMethod.setAccessible(true);

        Object inputs = createBlockVariantInputs(viClass);
        int rgba16f = GpuFormat.RGBA16_FLOAT.ordinal();
        int[] rtvFormats = new int[] {rgba16f, rgba16f, rgba16f, rgba16f};

        int totalOk = 0, totalFail = 0;
        StringBuilder failures = new StringBuilder();

        for (String zipName : PACKS) {
            Path zipPath = packsDir.resolve(zipName);
            Assumptions.assumeTrue(Files.isRegularFile(zipPath), "Missing pack: " + zipPath.toAbsolutePath());
            int packOk = 0, packFail = 0;
            try (ShaderPack pack = ShaderPack.open(zipPath)) {
                assertNotNull(pack.irisData(), zipName + " irisData is null");
                Map<String, String> gbufs = pack.irisData().gbufferHlsl();
                for (String prog : CORE_GBUFFERS) {
                    String fsKey = "shaders/iris_generated/" + prog + ".fs.hlsl";
                    String vsKey = "shaders/iris_generated/" + prog + ".vs.hlsl";
                    String fs = gbufs.getOrDefault(fsKey, readOrNull(pack, fsKey));
                    if (fs == null || fs.isEmpty()) continue;
                    String vs = gbufs.getOrDefault(vsKey, readOrNull(pack, vsKey));
                    if (vs == null || vs.isEmpty()) vs = minimalVsFallback();

                    long handle = 0L;
                    String err = null;
                    try {
                        Object adapted = buildOverride.invoke(null, inputs, vs, fs, rtvFormats);
                        ByteBuffer desc = (ByteBuffer) descMethod.invoke(adapted);
                        if (desc == null) err = "adapted desc is null";
                        else handle = Dx12Native.dx12CreateGraphicsPipeline(desc);
                    } catch (Throwable t) {
                        err = (t.getCause() != null ? t.getCause() : t).toString();
                    }
                    if (handle != 0L && err == null) {
                        packOk++; totalOk++;
                        Dx12Native.dx12DestroyPipeline(handle);
                        System.out.printf("[iris-gbuf-pso] OK   %s/%s%n", zipName, prog);
                    } else {
                        packFail++; totalFail++;
                        String msg = zipName + "/" + prog + ": " + (err != null ? err : "handle=0");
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
