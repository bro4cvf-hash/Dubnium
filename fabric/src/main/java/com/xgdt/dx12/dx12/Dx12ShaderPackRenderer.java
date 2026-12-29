package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * HLSL 光影包渲染器：把 {@link ShaderPackManifest} 描述的 pass 链录进当前命令列表。
 *
 * <p>不经过原版 GLSL → SPIR-V → SPIRV-Cross 链：光影包的 HLSL 直接交给
 * native 的 {@code D3DCompile}（vs_5_1 / ps_5_1，入口固定 {@code main}），
 * 管线描述缓冲由 {@link ShaderPackRendererPipelines} 按
 * {@link Dx12Native#dx12CreateGraphicsPipeline} 的布局打包。
 */
@Environment(EnvType.CLIENT)
public final class Dx12ShaderPackRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");

    /**
     * 自动注入到每个光影着色器头部的 uniform 声明（详见 {@link ShaderPackRendererShaders#UNIFORM_HEADER}）。
     */
    public static final String UNIFORM_HEADER = ShaderPackRendererShaders.UNIFORM_HEADER;

    private static final Dx12ShaderPackRenderer INSTANCE = new Dx12ShaderPackRenderer();

    private final ShaderPackRendererPipelines pipelines = new ShaderPackRendererPipelines();
    private final ShaderPackRendererCompute compute = new ShaderPackRendererCompute();
    private final ShaderPackRendererResources resources = new ShaderPackRendererResources();
    private final ShaderPackRendererUniforms uniforms = new ShaderPackRendererUniforms();

    private String loadedPackId = "";
    private long frameIndex;
    private long lastNanos;
    private float deltaSeconds;
    private boolean failureLogged;

    private Dx12ShaderPackRenderer() {
    }

    public static Dx12ShaderPackRenderer getInstance() {
        return INSTANCE;
    }

    /** 每帧调用：在世界渲染完成、GUI 绘制之前执行光影 pass 链。 */
    public void renderFrame() {
        ShaderPackManager manager = ShaderPackManager.getInstance();
        ShaderPack pack = manager.activeIfEnabled();
        if (pack == null) {
            OfflineRender.abort();
            if (Dx12RtScene.enabled) {
                Dx12RtScene.enabled = false;
                Dx12RtScene.clear();
            }
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        RenderTarget target = minecraft.gameRenderer.mainRenderTarget();
        GpuTexture colorTexture = target.getColorTexture();
        GpuTexture depthTexture = target.getDepthTexture();
        if (colorTexture == null || !(colorTexture instanceof Dx12GpuTexture color)
            || depthTexture == null || !(depthTexture instanceof Dx12GpuTexture depth)) {
            return;
        }
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        if (encoder == null) {
            return;
        }
        long ctx = encoder.nativeHandle();

        int width = color.getWidth(0);
        int height = color.getHeight(0);
        if (width <= 0 || height <= 0) {
            return;
        }

        try {
            if (!pack.id().equals(this.loadedPackId)) {
                invalidate();
                this.loadedPackId = pack.id();
            }
            execute(ctx, encoder, pack, color, depth, width, height, minecraft);
            this.failureLogged = false;
        } catch (Throwable t) {
            if (!this.failureLogged) {
                this.failureLogged = true;
                LOGGER.error("[shaderpack] 执行光影失败，本帧跳过", t);
            }
        }
    }

    private void execute(long ctx, Dx12CommandEncoderBackend encoder, ShaderPack pack,
                         Dx12GpuTexture color, Dx12GpuTexture depth,
                         int width, int height, Minecraft minecraft) {
        ShaderPackManifest manifest = pack.manifest();
        List<ShaderPackManifest.Pass> passes = new ArrayList<>();
        for (ShaderPackManifest.Pass pass : manifest.passes()) {
            if (pass.enabled()) {
                passes.add(pass);
            }
        }
        if (passes.isEmpty()) {
            return;
        }

        long now = System.nanoTime();
        if (this.lastNanos != 0L) {
            this.deltaSeconds = (now - this.lastNanos) / 1_000_000_000.0f;
        }
        this.lastNanos = now;
        this.frameIndex++;

        // P68：包内存在 raytrace pass 时才开启世界几何捕获，否则零开销。
        boolean hasRaytrace = passes.stream().anyMatch(ShaderPackManifest.Pass::isRaytrace);
        this.compute.updateRaytracing(hasRaytrace, minecraft);

        // 本帧只会用到主目标与深度两张纹理：先清掉上一帧残留的旧句柄视图，再分别建视图。
        this.resources.retainViews(color.handle(), depth.handle());
        Dx12GpuTextureView colorView = this.resources.view(color);
        Dx12GpuTextureView depthView = this.resources.view(depth);
        int sceneFormat = color.getFormat().ordinal();

        // 预热中间纹理，避免 pass 之间尺寸不一致。
        for (int i = 0; i < manifest.intermediateCount(); i++) {
            this.resources.intermediate(i, width, height);
        }

        // history_color 只有被真正引用时才分配（否则每帧白白多一次全屏拷贝）。
        boolean usesHistory = false;
        for (ShaderPackManifest.Pass pass : passes) {
            if (pass.inputs().contains("history_color")) {
                usesHistory = true;
                break;
            }
        }
        if (usesHistory) {
            this.resources.ensureHistory(ctx, width, height);
        }

        long uniformHandle = this.uniforms.ensureUniformBufferAndHandle();

        // 自定义纹理必须在第一个 BeginRenderPass 之前上传。
        this.resources.uploadPackTextures(encoder, pack, manifest, passes);

        String lastOutput = "scene_color";
        int passIndex = 0;

        // 光追 pass 之前必须先把本帧的 TLAS 建好。
        if (hasRaytrace) {
            this.compute.logRtStatsIfDue(ctx);
        }

        for (ShaderPackManifest.Pass pass : passes) {
            if (pass.isRaytrace()) {
                passIndex = this.compute.dispatchRaytracePass(ctx, pack, pass, depthView, width, height,
                    minecraft, passIndex, this.frameIndex, this.deltaSeconds, this.resources, this.uniforms);
                lastOutput = pass.output();
                continue;
            }
            if (pass.isCompute()) {
                int next = this.compute.dispatchComputePass(ctx, pack, pass, width, height, passIndex);
                if (next < 0) {
                    return;
                }
                passIndex = next;
                continue;
            }
            boolean sceneColor = pass.writesSceneColor();
            ShaderPackRendererTypes.Dx12TextureRef output = sceneColor
                ? new ShaderPackRendererTypes.Dx12TextureRef(color, colorView, sceneFormat)
                : this.resources.intermediateRef(pass.outputTargetIndex(), width, height);

            List<ShaderPackRendererTypes.Dx12TextureRef> inputs = new ArrayList<>(pass.inputs().size());
            for (String input : pass.inputs()) {
                inputs.add(this.resources.resolveInput(input, color, colorView, depth, depthView));
            }

            long pipeline = this.pipelines.pipelineFor(pack, pass, output.formatOrdinal(), inputs);
            if (pipeline == 0L) {
                LOGGER.error("[shaderpack][DIAG] pipeline==0 for composite pass '{}': "
                    + "D3DCompile failed or resource mismatch. pass inputs={}, output={}",
                    pass.name(), pass.inputs(), pass.output());
                return;
            }
            LOGGER.debug("[shaderpack][DIAG] pass '{}' pipeline OK (handle={}), inputs={}",
                pass.name(), pipeline, pass.inputs());

            int uniformOffset = this.uniforms.writeUniforms(pack, width, height, minecraft,
                pass.params(), passIndex, this.frameIndex, this.deltaSeconds);

            Dx12Native.dx12BeginRenderPass(ctx, new long[]{output.texture().handle()},
                new int[]{0}, new byte[]{0}, null, 0L, 0, (byte) 0, 0.0,
                0, 0, width, height);
            try {
                Dx12Native.dx12SetPipeline(ctx, pipeline, false);
                ShaderPackRendererPipelines.pushDescriptors(ctx, inputs,
                    this.compute.ssboList(pack, pass), uniformHandle, uniformOffset);
                Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
            } finally {
                Dx12Native.dx12EndRenderPass(ctx);
            }
            lastOutput = pass.output();
            passIndex++;
            LOGGER.debug("[shaderpack][DIAG] pass '{}' draw OK, lastOutput={}", pass.name(), lastOutput);
        }

        if (!"scene_color".equals(lastOutput)) {
            LOGGER.debug("[shaderpack][DIAG] lastOutput={} is not scene_color, running copy pass", lastOutput);
            ShaderPackRendererTypes.Dx12TextureRef source =
                this.resources.resolveInput(lastOutput, color, colorView, depth, depthView);
            long pipeline = this.pipelines.copyPipeline(sceneFormat);
            if (pipeline != 0L) {
                Dx12Native.dx12BeginRenderPass(ctx, new long[]{color.handle()}, new int[]{0},
                    new byte[]{0}, null, 0L, 0, (byte) 0, 0.0, 0, 0, width, height);
                int copyOffset = this.uniforms.writeUniforms(pack, width, height, minecraft, null,
                    passIndex, this.frameIndex, this.deltaSeconds);
                try {
                    Dx12Native.dx12SetPipeline(ctx, pipeline, false);
                    ShaderPackRendererPipelines.pushDescriptors(ctx, List.of(source),
                        uniformHandle, copyOffset);
                    Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
                } finally {
                    Dx12Native.dx12EndRenderPass(ctx);
                }
            }
        }

        if (usesHistory) {
            this.resources.captureHistory(ctx, pack, color, colorView, sceneFormat, width, height,
                minecraft, uniformHandle, passIndex, this.frameIndex, this.deltaSeconds,
                this.pipelines, this.uniforms);
        }

        if (OfflineRender.framePrepared()) {
            offlineAccumulate(ctx, pack, color, colorView, sceneFormat, width, height,
                minecraft, uniformHandle, passIndex);
        }

        this.uniforms.capturePreviousCamera(minecraft);
    }

    /**
     * 离线渲染的累积步骤：scene_color 与历史累积按 1/n 乒乓混合（fx:6/fx:7），
     * 再把累积结果贴回主目标显示——主目标里因此始终是收敛中的最终画面，
     * {@link OfflineRender#onFrameAccumulated()} 在最后一帧直接对它截图。
     */
    private void offlineAccumulate(long ctx, ShaderPack pack, Dx12GpuTexture color,
                                   Dx12GpuTextureView colorView, int sceneFormat, int width, int height,
                                   Minecraft minecraft, long uniformHandle, int passIndex) {
        int n = OfflineRender.sampleIndex();
        int srcIndex = (n & 1) == 0 ? 6 : 7;
        int dstIndex = (n & 1) == 0 ? 7 : 6;
        ShaderPackRendererTypes.Dx12TextureRef accumDst = this.resources.intermediateRef(dstIndex, width, height);
        ShaderPackRendererTypes.Dx12TextureRef accumSrc = this.resources.intermediateRef(srcIndex, width, height);

        long pipeline = this.pipelines.accumPipeline();
        if (pipeline == 0L) {
            OfflineRender.cancel("累积管线创建失败");
            return;
        }
        float weight = 1.0f / (n + 1);
        float reset = n == 0 ? 1.0f : 0.0f;
        int accumOffset = this.uniforms.writeUniforms(pack, width, height, minecraft,
            new float[]{weight, reset, 0.0f, 0.0f}, passIndex + 1, this.frameIndex, this.deltaSeconds);
        Dx12Native.dx12BeginRenderPass(ctx, new long[]{accumDst.texture().handle()},
            new int[]{0}, new byte[]{0}, null, 0L, 0, (byte) 0, 0.0, 0, 0, width, height);
        try {
            Dx12Native.dx12SetPipeline(ctx, pipeline, false);
            ShaderPackRendererPipelines.pushDescriptors(ctx, List.of(
                new ShaderPackRendererTypes.Dx12TextureRef(color, colorView, sceneFormat),
                accumSrc), uniformHandle, accumOffset);
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }

        long copy = this.pipelines.copyPipeline(sceneFormat);
        if (copy == 0L) {
            OfflineRender.cancel("展示管线创建失败");
            return;
        }
        int copyOffset = this.uniforms.writeUniforms(pack, width, height, minecraft, null,
            passIndex + 2, this.frameIndex, this.deltaSeconds);
        Dx12Native.dx12BeginRenderPass(ctx, new long[]{color.handle()}, new int[]{0},
            new byte[]{0}, null, 0L, 0, (byte) 0, 0.0, 0, 0, width, height);
        try {
            Dx12Native.dx12SetPipeline(ctx, copy, false);
            ShaderPackRendererPipelines.pushDescriptors(ctx, List.of(accumDst),
                uniformHandle, copyOffset);
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }
        OfflineRender.onFrameAccumulated();
    }

    static Matrix4f levelProjection(CameraRenderState camera, GameRenderState renderState) {
        return ShaderPackRendererUniforms.levelProjection(camera, renderState);
    }

    static Matrix4f applyCameraBob(Matrix4f projection, CameraRenderState camera,
                                   GameRenderState renderState) {
        return ShaderPackRendererUniforms.applyCameraBob(projection, camera, renderState);
    }

    /** 释放全部缓存（切换光影包 / 资源重载时调用）。 */
    public void invalidate() {
        OfflineRender.abort();
        this.pipelines.clear();
        this.resources.clear();
        this.uniforms.close();
        this.compute.clear();
        this.lastNanos = 0L;
        this.loadedPackId = "";
    }
}
