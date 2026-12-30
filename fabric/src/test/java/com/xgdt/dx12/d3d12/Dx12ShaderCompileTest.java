package com.xgdt.dx12.d3d12;

import com.xgdt.dx12.dx12.Dx12Native;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

/** Offline HLSL compilation tests for LOD pipelines and shaderpack passes. */
public class Dx12ShaderCompileTest {

    @Test
    @Order(7)
    void testLodComputeShaderCompiles() throws Exception {
        String src = com.xgdt.dx12.dx12.lod.LodShadersCompute.COMPUTE_SHADER;
        byte[] bytes = src.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        System.out.println("[lod-compute] shader source bytes=" + bytes.length);
        int constCount = com.xgdt.dx12.dx12.lod.LodRenderConstants.COMPUTE_CONST_COUNT;
        String failure = null;
        long handle = 0L;
        try {
            handle = Dx12Native.dx12CreateComputePipeline(bytes, 2, 3, constCount);
        } catch (Throwable t) {
            failure = t.toString();
        }
        System.out.println("[lod-compute] handle=" + handle + " failure=" + failure);
        assertNull(failure, "LOD compute pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "LOD compute pipeline handle must be non-zero");
        Dx12Native.dx12DestroyComputePipeline(handle);
    }

    /**
     * LOD 的顶点/像素着色器同样要离线校验。
     *
     * <p>像素着色器是 Java 字符串拼出来的 HLSL，语法错了只有进游戏才会暴露（画面里 LOD
     * 整块消失，日志只有一句「LOD 管线创建失败」）。这里直接调渲染器内部那条建管线路径，
     * 颜色格式用交换链的 RGBA8_UNORM（ordinal 6），编不过就让构建失败。
     */
    @Test
    @Order(9)
    void testLodGraphicsShadersCompile() throws Exception {
        String failure = null;
        long handle = 0L;
        try {
            handle = com.xgdt.dx12.dx12.lod.LodPipelines.createPipeline(6);
        } catch (Throwable t) {
            failure = (t.getCause() != null ? t.getCause() : t).toString();
        }
        System.out.println("[lod-graphics] handle=" + handle + " failure=" + failure);
        assertNull(failure, "LOD graphics pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "LOD graphics pipeline handle must be non-zero");
        Dx12Native.dx12DestroyPipeline(handle);
    }

    @Test
    @Order(10)
    void testVoxelGraphicsShadersCompile() throws Exception {
        for (boolean blend : new boolean[]{false, true}) {
            String failure = null;
            long handle = 0L;
            try {
                handle = com.xgdt.dx12.dx12.lod.LodPipelines.createVoxelPipeline(6, blend);
            } catch (Throwable t) {
                failure = (t.getCause() != null ? t.getCause() : t).toString();
            }
            System.out.println("[lod-voxel] blend=" + blend + " handle=" + handle + " failure=" + failure);
            assertNull(failure, "LOD voxel pipeline compile/create failed: " + failure);
            assertNotEquals(0L, handle, "LOD voxel pipeline handle must be non-zero");
            Dx12Native.dx12DestroyPipeline(handle);
        }
    }

    /**
     * P0 的原版覆盖遮罩着色器：全屏 VS + 采样深度的 PS，同样必须离线编过。
     * HLSL 里只要有一个语法错误，进游戏后体素 LOD 会整块消失。
     */
    @Test
    @Order(13)
    void testCoverageMaskShadersCompile() throws Exception {
        String failure = null;
        long handle = 0L;
        try {
            handle = com.xgdt.dx12.dx12.lod.LodPipelines.createCoverageMaskPipeline();
        } catch (Throwable t) {
            failure = (t.getCause() != null ? t.getCause() : t).toString();
        }
        System.out.println("[lod-coverage] handle=" + handle + " failure=" + failure);
        assertNull(failure, "LOD coverage mask pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "LOD coverage mask pipeline handle must be non-zero");
        Dx12Native.dx12DestroyPipeline(handle);
    }

    /**
     * GPU 剔除着色器（含 HZB 遮挡分支）必须能编过：它引用 t0/t1 + u0..u4，
     * 根签名少注册一个寄存器 CreateComputePipelineState 就会失败。
     */
    @Test
    @Order(14)
    void testVoxelCullShaderCompiles() throws Exception {
        String src = com.xgdt.dx12.dx12.lod.LodShadersCull.VOXEL_CULL_SHADER;
        int constCount = com.xgdt.dx12.dx12.lod.LodRenderConstants.VOXEL_CULL_CONST_COUNT;
        String failure = null;
        long handle = 0L;
        try {
            handle = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 2, 5, constCount);
        } catch (Throwable t) {
            failure = t.toString();
        }
        System.out.println("[lod-cull] consts=" + constCount + " handle=" + handle
            + " failure=" + failure);
        assertNull(failure, "LOD cull compute pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "LOD cull pipeline handle must be non-zero");
        // 顺带验证 dispatch 的 JNI 签名（新增 srvViews 参数）：ctx=0 应该返回
        // "no open command list"，而不是 UnsatisfiedLinkError/参数错位崩溃。
        String err = Dx12Native.dx12DispatchCompute(0L, handle, new int[constCount],
            new long[2], new int[2], new int[2], new int[2], new long[2],
            new long[5], new int[5], new int[5], new int[5], new long[5], 1, 1, 1);
        System.out.println("[lod-cull] dispatch err=" + err);
        assertNotNull(err, "dispatch with ctx=0 must return an error string");
        Dx12Native.dx12DestroyComputePipeline(handle);
    }

    /** HZB 深度网格构建着色器：Texture2D.Load + RWStructuredBuffer&lt;float&gt;。 */
    @Test
    @Order(15)
    void testHzbBuildShaderCompiles() throws Exception {
        String src = com.xgdt.dx12.dx12.lod.LodShadersCull.HZB_BUILD_SHADER;
        String failure = null;
        long handle = 0L;
        try {
            handle = Dx12Native.dx12CreateComputePipeline(
                src.getBytes(java.nio.charset.StandardCharsets.UTF_8), 1, 1, 4);
        } catch (Throwable t) {
            failure = t.toString();
        }
        System.out.println("[lod-hzb] handle=" + handle + " failure=" + failure);
        assertNull(failure, "HZB build compute pipeline compile/create failed: " + failure);
        assertNotEquals(0L, handle, "HZB build pipeline handle must be non-zero");
        Dx12Native.dx12DestroyComputePipeline(handle);
    }

    /**
     * 光影包（Foxy）全 pass 离线编译校验。
     *
     * <p>包里的 HLSL 只在进游戏实际渲染时才会被 {@code D3DCompile} 编译，语法错误
     * 不会让构建失败。这里按 {@code pipeline.json} 逐 pass 走渲染器同一条建管线路径：
     * composite 调 {@code createPipeline}（自带 {@code UNIFORM_HEADER} + 全屏 VS，
     * 并带上真实的 srv/uav 数量），compute 调 {@code dx12CreateComputePipeline}。
     */
    @Test
    @Order(12)
    void testShaderPackPassesCompile() throws Exception {
        java.nio.file.Path packRoot = java.nio.file.Path.of("..", "shaderpacks", "Foxy");
        Assumptions.assumeTrue(java.nio.file.Files.isDirectory(packRoot),
            "Foxy shaderpack not found: " + packRoot.toAbsolutePath());
        var manifest = com.xgdt.dx12.shaderpack.ShaderPackManifest.parse(
            java.nio.file.Files.readString(packRoot.resolve("shaders/pipeline.json")));
        assertFalse(manifest.passes().isEmpty(), "pipeline.json must declare passes");

        Class<?> renderer = Class.forName("com.xgdt.dx12.dx12.Dx12ShaderPackRenderer");
        java.lang.reflect.Field vsField = renderer.getDeclaredField("FULLSCREEN_VS");
        vsField.setAccessible(true);
        String fullscreenVs = (String) vsField.get(null);
        java.lang.reflect.Method createPipeline = renderer.getDeclaredMethod("createPipeline",
            String.class, String.class, int.class, int[].class, int.class, int.class);
        createPipeline.setAccessible(true);

        int sceneFormat = 6;   // RGBA8_UNORM，与交换链一致
        int fxFormat = com.mojang.renderpearl.api.GpuFormat.RGBA16_FLOAT.ordinal();
        for (var pass : manifest.passes()) {
            if (pass.isRaytrace()) {
                continue;   // 内置 DXR pass，没有 HLSL 源码
            }
            byte[] source = java.nio.file.Files.readAllBytes(packRoot.resolve(pass.fragment()));
            if (pass.isCompute()) {
                long handle = Dx12Native.dx12CreateComputePipeline(source,
                    pass.srvBufferCount(), pass.uavBufferCount(), 4);
                System.out.printf("  [pack] compute '%s' handle=%d srv=%d uav=%d%n",
                    pass.name(), handle, pass.srvBufferCount(), pass.uavBufferCount());
                assertNotEquals(0L, handle, "compute pass '" + pass.name() + "' failed to compile");
                Dx12Native.dx12DestroyComputePipeline(handle);
                continue;
            }
            int format = pass.writesSceneColor() ? sceneFormat : fxFormat;
            int[] inputTypes = new int[pass.inputs().size()];
            for (int i = 0; i < inputTypes.length; i++) {
                inputTypes[i] = 3;   // 默认线性 / CLAMP
                String input = pass.inputs().get(i);
                if (input.startsWith("texture:")) {
                    var decl = manifest.texture(input.substring("texture:".length()).trim());
                    if (decl != null) {
                        inputTypes[i] = decl.linear()
                            ? (decl.wrap() ? 7 : 3)
                            : (decl.wrap() ? 1 : 4);
                    }
                }
            }
            String fragment = new String(source, java.nio.charset.StandardCharsets.UTF_8);
            String failure = null;
            long handle = 0L;
            try {
                handle = (Long) createPipeline.invoke(null, fullscreenVs, fragment, format,
                    inputTypes, pass.srvBufferCount(), pass.uavBufferCount());
            } catch (Throwable t) {
                failure = (t.getCause() != null ? t.getCause() : t).toString();
            }
            System.out.printf("  [pack] composite '%s' handle=%d failure=%s%n",
                pass.name(), handle, failure);
            assertNull(failure, "composite pass '" + pass.name() + "' threw: " + failure);
            assertNotEquals(0L, handle, "composite pass '" + pass.name() + "' failed to compile");
            Dx12Native.dx12DestroyPipeline(handle);
        }
    }
}
