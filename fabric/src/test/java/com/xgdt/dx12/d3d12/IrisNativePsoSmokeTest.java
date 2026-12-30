package com.xgdt.dx12.d3d12;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.renderpearl.api.GpuFormat;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Real native D3D12 PSO creation smoke test across all 5 Modrinth Iris shaderpacks. */
public class IrisNativePsoSmokeTest {

    private static final List<String> PACKS = List.of(
        "MakeUp-UltraFast-9.6c.zip",
        "BSL_v10.1.10.zip",
        "ComplementaryReimagined_r5.10.1.zip",
        "Solas Shader V3.10.zip",
        "photon_v1.4.zip"
    );

    @Test
    void testAllFiveIrisPacksCreateNativePsos() throws Exception {
        Path packsDir = Path.of("run", "shaderpacks");
        Assumptions.assumeTrue(Files.isDirectory(packsDir), "shaderpacks dir missing: " + packsDir.toAbsolutePath());

        Class<?> rendererPipelines = Class.forName("com.xgdt.dx12.dx12.ShaderPackRendererPipelines");
        Method createPipeline = rendererPipelines.getDeclaredMethod(
            "createPipeline",
            String.class, String.class, int[].class,
            ShaderPackManifest.BlendSpec.class,
            int[].class, int.class, int.class, boolean.class
        );
        createPipeline.setAccessible(true);

        Class<?> shadersClass = Class.forName("com.xgdt.dx12.dx12.ShaderPackRendererShaders");
        var vsField = shadersClass.getDeclaredField("FULLSCREEN_VS");
        vsField.setAccessible(true);
        String fullscreenVs = (String) vsField.get(null);

        int rgba16f = GpuFormat.RGBA16_FLOAT.ordinal();
        int totalOk = 0;
        int totalFail = 0;
        int totalRealVs = 0;
        int totalFallbackVs = 0;
        StringBuilder failures = new StringBuilder();

        for (String zipName : PACKS) {
            Path zipPath = packsDir.resolve(zipName);
            Assumptions.assumeTrue(Files.isRegularFile(zipPath), "Missing pack: " + zipPath.toAbsolutePath());
            int packOk = 0;
            int packFail = 0;
            int packRealVs = 0;
            int packFallbackVs = 0;
            try (ShaderPack pack = ShaderPack.open(zipPath)) {
                ShaderPackManifest manifest = pack.manifest();
                assertFalse(manifest.passes().isEmpty(), zipName + " produced 0 passes");
                for (ShaderPackManifest.Pass pass : manifest.passes()) {
                    if (pass.isCompute() || pass.isRaytrace()) {
                        continue;
                    }
                    String frag = pack.readText(pass.fragment());
                    assertNotNull(frag, zipName + "/" + pass.name() + " missing fragment");
                    String vert = pass.vertex() != null ? pack.readText(pass.vertex()) : null;
                    if (vert != null) {
                        packRealVs++;
                        totalRealVs++;
                    } else {
                        vert = fullscreenVs;
                        packFallbackVs++;
                        totalFallbackVs++;
                    }
                    int outCount = Math.max(1, Math.min(8, pass.outputs().size()));
                    int[] outFormats = new int[outCount];
                    for (int i = 0; i < outCount; i++) {
                        outFormats[i] = rgba16f;
                    }
                    int[] inputTypes = buildInputTypes(manifest, pass);
                    long handle = 0L;
                    String err = null;
                    try {
                        handle = (Long) createPipeline.invoke(
                            null, vert, frag, outFormats, pass.blend(),
                            inputTypes, pass.srvBufferCount(), pass.uavBufferCount(), pack.isIris());
                    } catch (Throwable t) {
                        Throwable cause = t.getCause() != null ? t.getCause() : t;
                        err = cause.toString();
                    }
                    if (handle != 0L && err == null) {
                        packOk++;
                        totalOk++;
                        Dx12Native.dx12DestroyPipeline(handle);
                    } else {
                        packFail++;
                        totalFail++;
                        String msg = zipName + "/" + pass.name() + " (rt=" + outCount
                            + " in=" + inputTypes.length + "): " + (err != null ? err : "handle=0");
                        failures.append("  FAIL ").append(msg).append('\n');
                        System.out.println("[iris-pso] FAIL " + msg);
                    }
                }
            }
            System.out.printf("[iris-pso] %s: ok=%d fail=%d realVs=%d fallbackVs=%d%n",
                zipName, packOk, packFail, packRealVs, packFallbackVs);
        }

        System.out.printf("[iris-pso] TOTAL: ok=%d fail=%d realVs=%d fallbackVs=%d%n",
            totalOk, totalFail, totalRealVs, totalFallbackVs);
        assertEquals(0, totalFail, "Iris native PSO creation failures:\n" + failures);
        assertTrue(totalOk > 0, "Expected at least one Iris PSO created");
    }

    private static int[] buildInputTypes(ShaderPackManifest manifest, ShaderPackManifest.Pass pass) {
        int[] types = new int[pass.inputs().size()];
        for (int i = 0; i < types.length; i++) {
            String input = pass.inputs().get(i);
            types[i] = 3;
            if (input.startsWith("texture:")) {
                var decl = manifest.texture(input.substring("texture:".length()).trim());
                if (decl != null) {
                    types[i] = decl.linear() ? (decl.wrap() ? 7 : 3) : (decl.wrap() ? 1 : 4);
                }
            } else if ("shadow_color".equals(input) || "shadow_depth".equals(input)
                || input.startsWith("shadowtex") || input.startsWith("shadowcolor")) {
                types[i] = 8;
            }
        }
        return types;
    }
}
