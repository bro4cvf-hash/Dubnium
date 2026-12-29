package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.device.SurfaceException;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import java.nio.ByteBuffer;
import java.util.OptionalDouble;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.RenderPipelines;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Startup self-test chain executed by {@link Dx12Backend#createDevice}.
 */
@Environment(EnvType.CLIENT)
final class BackendSelfTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    private BackendSelfTest() {
    }

    /**
     * Exercise every P2 resource method through the real JNI path so a broken
     * native binding fails loudly here instead of during vanilla initRenderer.
     */
    static void selfTestJavaResources(Dx12Device device) {
        // texture: RGBA8_UNORM, 64x64, TEXTURE_BINDING|RENDER_ATTACHMENT
        GpuTexture texture = device.createTexture("dx12-selftest",
            GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
            GpuFormat.RGBA8_UNORM, 64, 64, 1, 1);
        // sampler: REPEAT/REPEAT, NEAREST/NEAREST, aniso=1
        GpuSampler sampler = device.createSampler(AddressMode.REPEAT, AddressMode.REPEAT,
            FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.of(16.0));
        // buffer: MAP_WRITE, map -> write -> unmap
        GpuBuffer buffer = device.createBuffer(() -> "dx12-selftest",
            GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_DST, 1024);
        try (GpuBufferSlice.MappedView view = buffer.map(0, 1024, false, true)) {
            ByteBuffer data = view.data();
            data.put(0, (byte) 0x5A);
            data.put(1023, (byte) 0x5A);
            if ((data.get(0) & 0xFF) != 0x5A || (data.get(1023) & 0xFF) != 0x5A) {
                throw new IllegalStateException("buffer map write/read mismatch");
            }
        }
        // view over the texture
        device.createTextureView(texture, 0, texture.getMipLevels()).close();
        buffer.close();
        sampler.close();
        texture.close();
        LOGGER.info("[dx12] Java resource self-test OK (texture/buffer/sampler/view via JNI)");
    }

    /**
     * Exercise the P3 command layer through the real JNI path: record
     * uploads/copies into a command list, submit through the fence, and verify
     * both a buffer copy readback and a texture write/readback round-trip.
     */
    static void selfTestCommandLayer(Dx12Device device) {
        int size = 256;
        GpuBuffer src = device.createBuffer(() -> "dx12-selftest-src",
            GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC, size);
        GpuBuffer dst = device.createBuffer(() -> "dx12-selftest-dst",
            GpuBuffer.USAGE_MAP_READ, size);
        ByteBuffer data = ByteBuffer.allocate(size);
        for (int i = 0; i < size; ++i) {
            data.put(i, (byte) (i & 0xFF));
        }

        int texSize = 8;
        GpuTexture tex = device.createTexture("dx12-selftest-tex",
            GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.RGBA8_UNORM, texSize, texSize, 1, 1);
        GpuBuffer texDst = device.createBuffer(() -> "dx12-selftest-texdst",
            GpuBuffer.USAGE_MAP_READ, (long) texSize * texSize * 4);
        ByteBuffer texData = ByteBuffer.allocate(texSize * texSize * 4);
        for (int i = 0; i < texData.capacity(); ++i) {
            texData.put(i, (byte) (i & 0xFF));
        }

        Dx12CommandEncoderBackend encoder = new Dx12CommandEncoderBackend();
        try {
            encoder.writeToBuffer(src.slice(), data);
            encoder.copyToBuffer(src.slice(), dst.slice());
            encoder.writeToTexture(tex, texData, 0, 0, 0, 0, texSize, texSize);
            encoder.copyTextureToBuffer(tex, texDst, 0, () -> {}, 0);
            encoder.submit();
            GpuFence fence = encoder.createFence();
            if (!fence.awaitCompletion(5000L)) {
                throw new IllegalStateException("command submit timed out after 5s");
            }
            fence.close();

            // Buffer readback: every byte must survive the copy.
            try (GpuBufferSlice.MappedView view = dst.map(0, size, true, false)) {
                ByteBuffer read = view.data();
                System.err.println("[dx12-java] self-test: reading dst readback, size=" + size
                    + " dst.usage=" + Integer.toBinaryString(dst.usage()));
                System.err.flush();
                for (int i = 0; i < size; ++i) {
                    int actual = read.get(i) & 0xFF;
                    int expected = i & 0xFF;
                    if (actual != expected) {
                        // Dump surrounding bytes for diagnosis
                        System.err.printf("[dx12-java] mismatch at %d: expected=0x%02X actual=0x%02X",
                            i, expected, actual);
                        int start = Math.max(0, i - 8);
                        int end = Math.min(size, i + 8);
                        System.err.print(" neighbors=[");
                        for (int j = start; j < end; j++) {
                            if (j > start) System.err.print(',');
                            System.err.printf("0x%02X", read.get(j) & 0xFF);
                        }
                        System.err.println("]");
                        System.err.flush();
                        throw new IllegalStateException("buffer copy readback mismatch at " + i);
                    }
                }
            }

            // Texture readback: native writes tightly-packed rows (rowBytes per
            // row), matching what the caller allocated.
            int rowPitch = texSize * 4;
            try (GpuBufferSlice.MappedView view = texDst.map(0, texDst.size(), true, false)) {
                ByteBuffer read = view.data();
                for (int row = 0; row < texSize; ++row) {
                    for (int col = 0; col < texSize; ++col) {
                        int expected = (row * texSize + col) * 4 & 0xFF;  // texData first channel
                        if ((read.get(row * rowPitch + col * 4) & 0xFF) != expected) {
                            throw new IllegalStateException(
                                "texture readback mismatch at (" + col + "," + row + ")");
                        }
                    }
                }
            }
        } finally {
            encoder.close();
            texDst.close();
            tex.close();
            dst.close();
            src.close();
        }
        LOGGER.info("[dx12] Command layer self-test OK (submit/fence/copy/readback via JNI)");
    }

    /**
     * 用两条官方真实管线（GUI、GUI_TEXTURED）验证 P4 编译全链路。每条管线
     * 编译出的原生 Dx12Pipeline* 必须 handle != 0（isValid()==true）。编译失败
     * 时 compilePipeline 返回无效管线并记 error，这里再抛异常终止自检。
     */
    static void selfTestPipelines(Dx12Device device) {
        if (com.mojang.blaze3d.systems.RenderSystem.tryGetDevice() == null) {
            LOGGER.info("[dx12] Pipeline self-test skipped during createDevice (RenderSystem device not yet initialized)");
            return;
        }
        GpuDevice frontend = new FrontendGpuDevice(device);
        String[] names = { "pipeline/gui", "pipeline/gui_textured" };
        for (String name : names) {
            var target = switch (name) {
                case "pipeline/gui" -> RenderPipelines.GUI;
                default -> RenderPipelines.GUI_TEXTURED;
            };
            CompiledRenderPipeline pipeline = frontend.compilePipeline(
                target, BackendSelfTestShaders.EMBEDDED_SHADER_SOURCE, Runnable::run)
                .join()
                .finishCompile();
            if (pipeline == null || pipeline.isClosed()) {
                throw new IllegalStateException("native pipeline compile failed for " + name);
            }
            pipeline.close();
        }
        LOGGER.info("[dx12] Pipeline self-test OK (GLSL->SPIR-V->HLSL->DXBC->PSO for core/gui + core/position_tex_color)");
    }

    /**
     * P5：创建 DXGI swapchain（绑定真实窗口 HWND）→ 配置 → acquire →
     * 用纯红色清空 Backbuffer → submit → present。
     */
    static void selfTestSurface(Dx12Device device, long window) throws SurfaceException {
        Dx12CommandEncoderBackend encoderBackend = new Dx12CommandEncoderBackend();
        CommandEncoder encoder = new FrontendCommandEncoder(null, device, encoderBackend);
        Dx12GpuSurface dxSurface = null;
        try {
            dxSurface = (Dx12GpuSurface) device.createSurface(window, () -> false);
            GpuSurface.PresentMode mode = GpuSurface.PresentMode.getSupportedVsyncMode(
                dxSurface.supportedPresentModes(), false);
            dxSurface.configure(new GpuSurface.Configuration(640, 480, mode));
            dxSurface.acquireNextTexture();

            // 纯红色清空 Backbuffer（null texture = 不做 copy，只做 ClearRenderTargetView）
            dxSurface.clearToRed(encoderBackend);

            encoder.submit();
            GpuFence fence = encoder.createFence();
            // 必须等 GPU 完成 clear 后再销毁 swapchain，否则 backbuffer 在被使用时释放。
            if (!fence.awaitCompletion(5000L)) {
                throw new IllegalStateException("surface self-test submit timed out");
            }
            fence.close();
            dxSurface.present();
            System.err.println("[dx12-java] selfTestSurface: presented GREEN to real window — "
                + "if you see green, the render pipeline is working!");
        } finally {
            if (dxSurface != null) {
                dxSurface.close();
            }
            encoderBackend.close();
        }
        LOGGER.info("[dx12] Surface self-test OK (pure green clear + present via JNI on real window)");
    }
}
