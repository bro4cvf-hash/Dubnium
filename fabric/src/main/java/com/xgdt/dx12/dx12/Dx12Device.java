package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import com.mojang.renderpearl.backend.api.SpvModule;
import com.mojang.renderpearl.util.ShaderCompileException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * D3D12 implementation of the vanilla {@link GpuDeviceBackend} factory.
 *
 * P2 scope: every resource-creating method (texture / buffer / sampler /
 * texture view) creates real D3D12 resources through dx12_mc.dll. The render
 * pipeline methods (surface / command encoder / pipeline / query pool) are
 * stubbed and arrive in P3+.
 */
@Environment(EnvType.CLIENT)
public class Dx12Device implements GpuDeviceBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    /** P15 诊断：标记 DX12 后端是否已成功初始化。 */
    private static volatile boolean initialized = false;
    public static boolean isInitialized() { return initialized; }

    /** P38 诊断：捕获 "Lightmap" 标签的 16×16 纹理（世界 + UI 光照贴图），供 submit() 后读回验证内容与朝向。 */
    private static volatile long debugLightmapHandle = 0L;
    public static long getDebugLightmapHandle() { return debugLightmapHandle; }
    private final DeviceInfo deviceInfo;

    // 官方 VulkanDevice 构造时创建一次共享 CommandEncoder，createCommandEncoder()
    // 每次返回同一实例（blit 与 submit 用同一 encoder，整帧命令一次提交）。
    private @Nullable Dx12CommandEncoderBackend sharedCommandEncoder;

    /**
     * 当前设备的共享编码器静态引用：供光影包渲染器等旁路录制方在
     * {@code RenderSystem.getDevice().createCommandEncoder()} 只暴露包装类时取到
     * 真正的 backend（原生 ctx 句柄）。
     */
    private static volatile @Nullable Dx12CommandEncoderBackend sharedEncoder;

    public static @Nullable Dx12CommandEncoderBackend sharedEncoder() {
        return sharedEncoder;
    }

    public Dx12Device() {
        String probe = Dx12Native.dx12CreateDevice();
        LOGGER.info("[dx12] Device probe + resource self-test: {}", probe);
        LOGGER.info("[dx12] Capabilities: {}", Dx12Native.dx12GetCapabilities());
        // P67：DXR 冒烟测试——仅在 DX12_RT_DEMO=1 或 DX12_DIAG_DXR=1 时运行。
        if ("1".equals(System.getenv("DX12_RT_DEMO")) || "1".equals(System.getenv("DX12_DIAG_DXR"))) {
            LOGGER.info("[dx12] {}", Dx12Native.dx12RunDxrSmokeTest());
        }
        long frequency = Dx12Native.dx12GetTimestampFrequency();
        if (frequency == 0) {
            LOGGER.warn("[dx12] GetTimestampFrequency returned 0; timestampPeriod=1.0");
        }
        this.deviceInfo = DeviceSupport.buildDeviceInfo(DeviceSupport.parseAdapterName(probe), frequency);
        // P33：启动独立渲染线程（异步流水线：渲染线程负责 acquire/present/fence-wait，
        // 主线程负责命令录制）。在 createCommandEncoder 之前初始化，确保渲染线程已就绪。
        Dx12Native.dx12InitAsyncRenderer(1);
        // P33：初始化 CPU/GPU 并行录制上下文（分区描述符堆 + bundle 池 + worker 池）。
        // 失败会自动退回单线程录制，不影响功能。
        Dx12AsyncContext.init();
        SkyFarPlane.markPipelinePatchWired(true);
        initialized = true;
    }

    // -----------------------------------------------------------------------
    // P2: real D3D12 resources
    // -----------------------------------------------------------------------

    @Override
    public GpuSampler createSampler(AddressMode addressModeU, AddressMode addressModeV,
        FilterMode minFilter, FilterMode magFilter, int maxAnisotropy, OptionalDouble maxLod) {
        return new Dx12GpuSampler(addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod);
    }

    public GpuTexture createTexture(@Nullable Supplier<String> label, @GpuTexture.Usage int usage,
        GpuFormat format, int width, int height, int depthOrLayers, int mipLevels) {
        String name = label == null ? "" : label.get();
        return captureDebugLightmap(new Dx12GpuTexture(usage, name, format, width, height,
            depthOrLayers, mipLevels), name, width, height);
    }

    @Override
    public GpuTexture createTexture(@Nullable String label, @GpuTexture.Usage int usage,
        GpuFormat format, int width, int height, int depthOrLayers, int mipLevels) {
        String name = label == null ? "" : label;
        return captureDebugLightmap(new Dx12GpuTexture(usage, name, format, width, height,
            depthOrLayers, mipLevels), name, width, height);
    }

    /** P38 诊断：Lightmap 类创建的两张 16×16 光照纹理（世界 + UI）都打 "Lightmap" 标签；捕获第一张。 */
    private static GpuTexture captureDebugLightmap(Dx12GpuTexture tex, String name,
        int width, int height) {
        if (debugLightmapHandle == 0L && "Lightmap".equals(name)
            && width == 16 && height == 16) {
            debugLightmapHandle = tex.handle();
            System.err.println("[dx12-java] P38 capture Lightmap texture handle=0x"
                + Long.toHexString(debugLightmapHandle) + " usage=" + tex.usage());
            System.err.flush();
        }
        return tex;
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        return new Dx12GpuTextureView(texture, baseMipLevel, mipLevels);
    }

    @Override
    public GpuBuffer createBuffer(@Nullable Supplier<String> label, @GpuBuffer.Usage int usage, long size) {
        return new Dx12GpuBuffer(usage, size);
    }

    @Override
    public GpuBuffer createBuffer(@Nullable Supplier<String> label, @GpuBuffer.Usage int usage,
        ByteBuffer data) {
        // Mirror of the official VulkanDevice.createBuffer(data): allocate a buffer
        // with COPY_DST and upload the data through the command encoder.
        GpuBuffer buffer = this.createBuffer(label, usage | GpuBuffer.USAGE_COPY_DST, data.remaining());
        Dx12CommandEncoderBackend shared = sharedEncoder;
        if (shared != null && shared.listOpen && !shared.dx12HasActiveRenderPass()
            && RenderSystem.isOnRenderThread()) {
            shared.writeToBuffer(buffer.slice(), data);
            return buffer;
        }
        Dx12CommandEncoderBackend encoder = new Dx12CommandEncoderBackend();
        try {
            encoder.writeToBuffer(buffer.slice(), data);
            encoder.submitUploadSync();
        } finally {
            encoder.close();
        }
        return buffer;
    }

    // -----------------------------------------------------------------------
    // P3+: surface / encoder / pipelines / queries
    // -----------------------------------------------------------------------

    @Override
    public GpuSurfaceBackend createSurface(long sdlWindow, BooleanSupplier isWindowMinimized) {
        int props = SDLVideo.SDL_GetWindowProperties(sdlWindow);
        long hwnd = SDLProperties.SDL_GetPointerProperty(
            props, SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0L);
        if (hwnd == 0L) {
            throw new IllegalStateException("SDL_PROP_WINDOW_WIN32_HWND_POINTER returned null for window " + sdlWindow);
        }
        return new Dx12GpuSurface(hwnd);
    }

    @Override
    public CommandEncoderBackend createCommandEncoder() {
        // 共享单例：全帧 blit/绘制/submit 落同一 CommandContext（官方语义）。
        Dx12CommandEncoderBackend encoder = this.sharedCommandEncoder;
        if (encoder == null) {
            encoder = new Dx12CommandEncoderBackend(this);
            this.sharedCommandEncoder = encoder;
            sharedEncoder = encoder;
        }
        return encoder;
    }

    @Override
    public BackendRenderPipeline.Pending compilePipeline(BackendRenderPipeline.CreateInfo info) {
        String pipeName = info.name();
        BackendRenderPipeline.CreateInfo.Shader vertShader = null;
        BackendRenderPipeline.CreateInfo.Shader fragShader = null;
        for (BackendRenderPipeline.CreateInfo.Shader s : info.shaders()) {
            if (s.module().type() == ShaderType.VERTEX) {
                vertShader = s;
            } else if (s.module().type() == ShaderType.FRAGMENT) {
                fragShader = s;
            }
        }
        if (vertShader == null || fragShader == null) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED: missing vertex or fragment SpvModule", pipeName);
            return () -> new Dx12CompiledRenderPipeline(info, 0L, null, false);
        }
        try {
            SpvModule vsMod = vertShader.module();
            SpvModule psMod = fragShader.module();
            List<SpvModule.Reflection.InterfaceVariable> vsInputs = vsMod.reflect().inputs();
            int pushConstantSlot = info.pushConstantsSize() > 0 ? info.uniforms().size() : -1;
            String rawVertHlsl = IntermediaryShaderHlsl.spvToHlsl(
                vertShader.name(), vsMod.spv(), vsInputs, true, pushConstantSlot);
            if (Dx12ShaderCompiler.isScreenQuadVertexShader(vertShader.name())) {
                rawVertHlsl = Dx12ShaderCompiler.flipScreenQuadTexCoordY(rawVertHlsl);
            }
            String rawFragHlsl = IntermediaryShaderHlsl.spvToHlsl(
                fragShader.name(), psMod.spv(), List.of(), false, pushConstantSlot);
            List<String> semanticNames = buildSemanticNames(vsInputs, info.attribBindings().size());
            Dx12CompiledRenderPipeline.VariantInputs inputs =
                Dx12CompiledRenderPipeline.VariantInputs.capture(
                    info, rawVertHlsl, rawFragHlsl, semanticNames);
            long defaultHandle = inputs.compileVariant(false, false);
            long preFlipY = 0L;
            long preSky = 0L;
            if (defaultHandle == 0L) {
                LOGGER.error("[dx12-java] {} COMPILE FAILED (native): dx12CreateGraphicsPipeline returned 0", pipeName);
            } else {
                if (pipeName.contains("/item_cutout") || pipeName.contains("/item_translucent")
                    || pipeName.contains("/entity_cutout")) {
                    preFlipY = inputs.compileVariant(true, false);
                }
                if (SkyFarPlane.isSkyPipelineLocation(pipeName)) {
                    preSky = inputs.compileVariant(false, true);
                }
                LOGGER.info("[dx12-java] {}{} COMPILE OK (handle={})", pipeName, pipelineTag(info), defaultHandle);
            }
            final long flipYHandle = preFlipY;
            final long skyHandle = preSky;
            return () -> {
                Dx12CompiledRenderPipeline p = new Dx12CompiledRenderPipeline(info, defaultHandle, inputs, false);
                p.seedVariants(flipYHandle, skyHandle);
                return p;
            };
        } catch (ShaderCompileException e) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED (spvc): {}", pipeName, e.getMessage());
            return () -> new Dx12CompiledRenderPipeline(info, 0L, null, false);
        }
    }

    private static String pipelineTag(BackendRenderPipeline.CreateInfo info) {
        int strideSum = 0;
        int h = 17;
        for (BackendRenderPipeline.CreateInfo.VertexBuffer vb : info.vertexBuffers()) {
            strideSum += vb.stride();
            h = 31 * h + vb.stride();
        }
        h = 31 * h + info.attribBindings().size();
        h = 31 * h + info.uniforms().size();
        h = 31 * h + info.pushConstantsSize();
        h = 31 * h + info.primitiveTopology().ordinal();
        h = 31 * h + (info.cull() ? 1 : 0);
        h = 31 * h + info.colorTargetStates().size();
        return " [vb=" + strideSum + " u=" + info.uniforms().size()
            + " pc=" + info.pushConstantsSize() + " h=" + Integer.toHexString(h) + "]";
    }

    private static List<String> buildSemanticNames(
        List<SpvModule.Reflection.InterfaceVariable> vsInputs, int attribCount) {
        int maxLoc = -1;
        for (SpvModule.Reflection.InterfaceVariable v : vsInputs) {
            if (v.location() > maxLoc) {
                maxLoc = v.location();
            }
        }
        int count = Math.max(maxLoc + 1, attribCount);
        List<String> semantics = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            semantics.add(i == 0 ? "POSITION" : ("TEXCOORD" + (i - 1)));
        }
        return semantics;
    }

    @Override
    public GpuQueryPool createTimestampQueryPool(int size) {
        return new Dx12GpuQueryPool(size);
    }

    @Override
    public long getTimestampCalibrationOffset() {
        return 0L;
    }

    @Override
    public List<String> getLastDebugMessages() {
        return List.of();
    }

    @Override
    public boolean isDebuggingEnabled() {
        return false;
    }

    @Override
    public DeviceInfo getDeviceInfo() {
        return this.deviceInfo;
    }

    @Override
    public void close() {
        Thread watchdog = DeviceSupport.startCloseWatchdog();
        SkyFarPlane.markPipelinePatchWired(false);
        DeviceSupport.appendJavaLog("device.close: begin");
        com.xgdt.dx12.terrain.GpuTerrainManager.shutdownIfInitialized();
        com.xgdt.dx12.entity.GpuEntityManager.shutdownIfInitialized();
        // 镜像官方 VulkanDevice.close()：先销毁共享 encoder 再清管线缓存。
        // 注意：encoder.close() 对共享 encoder 不调用 dx12DestroyCommandEncoder
        // （避免 CubeMap.render() 内部 close 时意外销毁 ctx），此处显式销毁。
        Dx12CommandEncoderBackend encoder = this.sharedCommandEncoder;
        if (encoder != null) {
            encoder.close();
            Dx12Native.dx12DestroyCommandEncoder(encoder.nativeHandle());
            this.sharedCommandEncoder = null;
            sharedEncoder = null;
        }
        DeviceSupport.appendJavaLog("device.close: after sharedEncoder.close");
        // P33：先停 worker 池并销毁 bundle/描述符 native 资源，再销毁渲染线程。
        Dx12AsyncContext.shutdown();
        DeviceSupport.appendJavaLog("device.close: after asyncContext.shutdown");
        // P33：销毁独立渲染线程。
        Dx12Native.dx12DestroyAsyncRenderer();
        DeviceSupport.appendJavaLog("device.close: done");
        watchdog.interrupt();
    }
}
