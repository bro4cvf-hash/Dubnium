package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.preprocessor.GlslPreprocessor;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.vulkan.glsl.ShaderCompileException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pipeline and intermediary shader caches extracted from {@link Dx12Device}.
 */
@Environment(EnvType.CLIENT)
final class DevicePipelineCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    // P4: pipeline + shader caches（镜像官方 VulkanDevice）
    private final Map<RenderPipeline, Dx12CompiledRenderPipeline> pipelineCache = new IdentityHashMap<>();
    /**
     * P31：flipY 变体管线缓存（GUI 离屏 pass 专用，避免与主世界实体管线共享）。
     * 与 {@link #pipelineCache} 同样使用 IdentityHashMap 按引用相等查找，避免包装键对象分配。
     */
    private final Map<RenderPipeline, Dx12CompiledRenderPipeline> pipelineCacheFlipY = new IdentityHashMap<>();
    /**
     * Wave 4C：延迟天空变体管线缓存（按 {@link SkyFarPlane.PipelineKey} 隔离，
     * 避免污染普通天空管线及不同深度约定）。
     */
    private final Map<SkyFarPlane.PipelineKey, Dx12CompiledRenderPipeline> pipelineCacheDeferredSky = new HashMap<>();
    private final Map<ShaderCompilationKey, Dx12IntermediaryShaderModule> shaderCache = new HashMap<>();
    @Nullable
    private Dx12ShaderCompiler glslCompiler;
    /** 默认 ShaderSource（createDevice 传入的官方 shader 管理器）；precompile/getOrCompilePipeline 用。 */
    @Nullable
    private final ShaderSource defaultShaderSource;

    DevicePipelineCache(@Nullable ShaderSource defaultShaderSource) {
        this.defaultShaderSource = defaultShaderSource;
    }

    Dx12CompiledRenderPipeline getOrCompilePipeline(RenderPipeline pipeline, boolean flipY) {
        Map<RenderPipeline, Dx12CompiledRenderPipeline> cache =
            flipY ? this.pipelineCacheFlipY : this.pipelineCache;
        Dx12CompiledRenderPipeline cached = cache.get(pipeline);
        if (cached != null) {
            return cached;
        }
        Dx12CompiledRenderPipeline compiled =
            this.compilePipeline(pipeline, this.defaultShaderSource, flipY, false);
        cache.put(pipeline, compiled);
        return compiled;
    }

    Dx12CompiledRenderPipeline getOrCompilePipeline(
        RenderPipeline pipeline, boolean flipY, boolean deferredSky) {
        if (!deferredSky || flipY) {
            return this.getOrCompilePipeline(pipeline, flipY);
        }
        boolean zZeroToOne = SkyFarPlane.isZeroToOneDepth();
        SkyFarPlane.PipelineKey key = SkyFarPlane.pipelineCacheKey(pipeline, zZeroToOne, true);
        Dx12CompiledRenderPipeline cached = this.pipelineCacheDeferredSky.get(key);
        if (cached != null) {
            return cached;
        }
        Dx12CompiledRenderPipeline compiled =
            this.compilePipeline(pipeline, this.defaultShaderSource, false, true);
        this.pipelineCacheDeferredSky.put(key, compiled);
        return compiled;
    }

    CompiledRenderPipeline precompilePipeline(RenderPipeline pipeline,
        @Nullable ShaderSource shaderSource) {
        ShaderSource source = shaderSource == null ? this.defaultShaderSource : shaderSource;
        Dx12CompiledRenderPipeline cached = this.pipelineCache.get(pipeline);
        if (cached == null) {
            cached = this.compilePipeline(pipeline, source, false, false);
            this.pipelineCache.put(pipeline, cached);
        }
        String loc = pipeline.getLocation().toString();
        if ((loc.contains("/item_cutout") || loc.contains("/item_translucent"))
            && !this.pipelineCacheFlipY.containsKey(pipeline)) {
            Dx12CompiledRenderPipeline compiledFlipY = this.compilePipeline(pipeline, source, true, false);
            this.pipelineCacheFlipY.put(pipeline, compiledFlipY);
        }
        if (SkyFarPlane.isSkyPipeline(pipeline)) {
            boolean zZeroToOne = SkyFarPlane.isZeroToOneDepth();
            SkyFarPlane.PipelineKey skyKey = SkyFarPlane.pipelineCacheKey(pipeline, zZeroToOne, true);
            if (!this.pipelineCacheDeferredSky.containsKey(skyKey)) {
                Dx12CompiledRenderPipeline compiledSky = this.compilePipeline(pipeline, source, false, true);
                this.pipelineCacheDeferredSky.put(skyKey, compiledSky);
            }
        }
        return cached;
    }

    void clear() {
        this.pipelineCache.values().forEach(Dx12CompiledRenderPipeline::close);
        this.pipelineCache.clear();
        this.pipelineCacheFlipY.values().forEach(Dx12CompiledRenderPipeline::close);
        this.pipelineCacheFlipY.clear();
        this.pipelineCacheDeferredSky.values().forEach(Dx12CompiledRenderPipeline::close);
        this.pipelineCacheDeferredSky.clear();
        this.shaderCache.values().forEach(Dx12IntermediaryShaderModule::close);
        this.shaderCache.clear();
    }

    void closeCompiler() {
        Dx12ShaderCompiler compiler = this.glslCompiler;
        if (compiler != null) {
            compiler.close();
            this.glslCompiler = null;
        }
    }

    /**
     * 编译一条管线：取顶点/片元 shader（缓存）-> GLSL 编译 -> HLSL -> 打包
     * desc -> 原生层 D3DCompile + root signature + 双 PSO。任何失败都返回
     * handle=0 的无效管线（isValid()==false），镜像官方 compilePipeline。
     *
     * @param flipY P31：true 时注入 shader Y-flip + 关闭背面剔除（GUI 离屏 pass 专用）。
     */
    private Dx12CompiledRenderPipeline compilePipeline(RenderPipeline pipeline,
        @Nullable ShaderSource shaderSource, boolean flipY, boolean deferredSky) {
        String pipeName = pipeline.getLocation().toString();
        Dx12IntermediaryShaderModule vertexShader = this.getOrCompileShader(
            pipeline.getVertexShader(), ShaderType.VERTEX, pipeline.getShaderDefines(), shaderSource);
        Dx12IntermediaryShaderModule fragmentShader = this.getOrCompileShader(
            pipeline.getFragmentShader(), ShaderType.FRAGMENT, pipeline.getShaderDefines(), shaderSource);
        if (vertexShader == Dx12IntermediaryShaderModule.INVALID) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED (vertex): shader {} invalid",
                pipeName, pipeline.getVertexShader());
            return new Dx12CompiledRenderPipeline(pipeline, 0L, vertexShader, fragmentShader, "", "", deferredSky);
        }
        if (fragmentShader == Dx12IntermediaryShaderModule.INVALID) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED (fragment): shader {} invalid",
                pipeName, pipeline.getFragmentShader());
            return new Dx12CompiledRenderPipeline(pipeline, 0L, vertexShader, fragmentShader, "", "", deferredSky);
        }
        try {
            Dx12CompiledShader compiled = this.getOrCreateCompiler()
                .compile(pipeline, vertexShader, fragmentShader, flipY, deferredSky);
            ByteBuffer desc = DevicePipelineDescBuilder.buildNativeDesc(compiled, pipeline, flipY, deferredSky);
            long handle = Dx12Native.dx12CreateGraphicsPipeline(desc);
            if (handle == 0) {
                LOGGER.error("[dx12-java] {} COMPILE FAILED (native): dx12CreateGraphicsPipeline returned 0",
                    pipeName);
                return new Dx12CompiledRenderPipeline(pipeline, 0L, vertexShader, fragmentShader, "", "", deferredSky);
            }
            LOGGER.info("[dx12-java] {}{} COMPILE OK (handle={})",
                pipeName, deferredSky ? " [deferred-sky]" : "", handle);
            return new Dx12CompiledRenderPipeline(pipeline, handle,
                vertexShader, fragmentShader, compiled.vertexHlsl(), compiled.fragmentHlsl(), deferredSky);
        } catch (ShaderCompileException e) {
            LOGGER.error("[dx12-java] {} COMPILE FAILED (compile): {}", pipeName, e.getMessage());
            return new Dx12CompiledRenderPipeline(pipeline, 0L, vertexShader, fragmentShader, "", "", deferredSky);
        }
    }

    private Dx12IntermediaryShaderModule getOrCompileShader(Identifier id, ShaderType type,
        ShaderDefines defines, @Nullable ShaderSource shaderSource) {
        ShaderCompilationKey key = new ShaderCompilationKey(id, type, defines);
        return this.shaderCache.computeIfAbsent(key, ignored -> this.compileShader(key, shaderSource));
    }

    private Dx12IntermediaryShaderModule compileShader(ShaderCompilationKey key,
        @Nullable ShaderSource shaderSource) {
        if (shaderSource == null) {
            LOGGER.error("Couldn't find source for {} shader ({})", key.type(), key.id());
            return Dx12IntermediaryShaderModule.INVALID;
        }
        String source = shaderSource.get(key.id(), key.type());
        if (source == null) {
            LOGGER.error("Couldn't find source for {} shader ({})", key.type(), key.id());
            return Dx12IntermediaryShaderModule.INVALID;
        }
        String sourceWithDefines = GlslPreprocessor.injectDefines(source, key.defines());
        try {
            return this.getOrCreateCompiler().createIntermediary(
                key.id().toDebugFileName(), sourceWithDefines, key.type());
        } catch (ShaderCompileException e) {
            LOGGER.error("Couldn't compile {} shader {}: {}", key.type(), key.id(), e.getMessage());
            return Dx12IntermediaryShaderModule.INVALID;
        }
    }

    private Dx12ShaderCompiler getOrCreateCompiler() {
        Dx12ShaderCompiler compiler = this.glslCompiler;
        if (compiler == null) {
            compiler = new Dx12ShaderCompiler();
            this.glslCompiler = compiler;
        }
        return compiler;
    }

    /** 着色器编译缓存键：id + 阶段 + defines（镜像官方 VulkanDevice.ShaderCompilationKey）。 */
    private record ShaderCompilationKey(Identifier id, ShaderType type, ShaderDefines defines) {
        @Override
        public String toString() {
            String s = this.id + " (" + this.type + ")";
            return this.defines.isEmpty() ? s : s + " with " + this.defines;
        }
    }
}
