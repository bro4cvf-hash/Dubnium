package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.RenderTarget;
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
    private final ArrayList<ShaderPackManifest.Pass> activePasses = new ArrayList<>();
    private final ArrayList<ShaderPackRendererTypes.Dx12TextureRef> passInputs = new ArrayList<>();
    private final int[] swapIndices = new int[8];
    private final long[][] rtHandlesPool = new long[9][];
    private final int[][] outFmtPool = new int[9][], loadOpPool = new int[9][];
    private final byte[][] clearFlagPool = new byte[9][];
    private final float[][] clearColorPool = new float[9][];
    private final long[] singleRt = new long[1];
    private long[] gbufferHandles = new long[0]; private int[] gbufferFormats = new int[0];
    private final long[] gbufferSrvHandles = new long[IrisGbufferTargets.MAX_COLORTEX];
    private String loadedPackId = ""; private long frameIndex, lastNanos; private float deltaSeconds;
    private boolean failureLogged, firstFrameLogged, gbufferPreCleared, prepareExecutedThisFrame;
    private int foldClearMask;

    private Dx12ShaderPackRenderer() {
        for (int i = 1; i <= 8; i++) {
            this.rtHandlesPool[i] = new long[i]; this.outFmtPool[i] = new int[i];
            this.loadOpPool[i] = new int[i]; this.clearFlagPool[i] = new byte[i];
            this.clearColorPool[i] = new float[i * 4];
        }
    }

    public static Dx12ShaderPackRenderer getInstance() {
        return INSTANCE;
    }

    /** Pre-level Iris G-buffer UBO and colortex0..7 MRT setup; zero-cost when override is inactive. */
    public void beginIrisLevelFrame() {
        this.gbufferPreCleared = false; this.prepareExecutedThisFrame = false;
        if (!IrisGbufferRuntime.isOverrideEnabled() || !IrisGbufferRuntime.isActive()) return;
        ShaderPack pack = ShaderPackManager.getInstance().activeIfEnabled();
        if (pack == null || !pack.isIris()) return;
        Minecraft minecraft = Minecraft.getInstance();
        RenderTarget target = minecraft == null || minecraft.gameRenderer == null
            ? null : minecraft.gameRenderer.mainRenderTarget();
        if (target == null || !(target.getColorTexture() instanceof Dx12GpuTexture color)) return;
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        int width = color.getWidth(0), height = color.getHeight(0);
        if (encoder == null || width <= 0 || height <= 0) return;
        if (!pack.id().equals(this.loadedPackId)) {
            resetCaches();
            this.loadedPackId = pack.id();
        }
        ShaderPackManifest manifest = pack.manifest();
        this.resources.setBufferSpecs(manifest.fxBuffers());
        int mrtCount = Math.min(IrisGbufferTargets.MAX_COLORTEX, Math.max(manifest.intermediateCount(), IrisGbufferRuntime.maxRequiredTargets()));
        if (mrtCount <= 0) return;
        if (this.gbufferHandles.length != mrtCount) { this.gbufferHandles = new long[mrtCount]; this.gbufferFormats = new int[mrtCount]; }
        long[] mrtHandles = this.gbufferHandles; int[] mrtFormats = this.gbufferFormats;
        for (int i = 0; i < mrtCount; i++) {
            ShaderPackRendererTypes.Intermediate rt = this.resources.intermediate(i, width, height);
            mrtHandles[i] = rt.texture().handle(); mrtFormats[i] = rt.format().ordinal();
        }
        this.resources.clearConfiguredIntermediates(encoder.nativeHandle(), mrtCount, width, height);
        this.gbufferPreCleared = true;
        long uniformHandle = this.uniforms.ensureUniformBufferAndHandle(pack);
        int uniformOffset = this.uniforms.writeUniforms(pack, width, height, minecraft, null,
            0, this.frameIndex + 1, this.deltaSeconds);
        IrisGbufferRuntime.setActiveIrisUbo(uniformHandle, uniformOffset, IrisUniformWriter.IRIS_UBO_SLOT);
        IrisGbufferRuntime.setGbufferTargets(mrtHandles, mrtFormats);
        long shadowView = IrisShadowRunner.renderIfActive(pack, encoder.nativeHandle(), this.uniforms.irisWriter(), this.frameIndex);
        IrisGbufferRuntime.setActiveShadowView(shadowView);
        this.resources.setLiveShadowView(shadowView);
        List<ShaderPackManifest.Pass> prep = this.activePasses; prep.clear();
        for (ShaderPackManifest.Pass p : manifest.passes())
            if (p.enabled() && !p.isRaytrace() && !p.isCompute() && isPreparePass(p)) prep.add(p);
        if (!prep.isEmpty() && target.getDepthTexture() instanceof Dx12GpuTexture depth) {
            this.resources.retainViews(color.handle(), depth.handle());
            Dx12GpuTextureView colorView = this.resources.view(color), depthView = this.resources.view(depth);
            this.resources.uploadPackTextures(encoder, pack, manifest, prep);
            this.resources.ensureFallbacks(encoder, prep);
            this.foldClearMask = 0; int pIdx = 0;
            for (ShaderPackManifest.Pass p : prep) {
                if (runGraphicsPass(encoder.nativeHandle(), pack, p, color, colorView, depth, depthView,
                        color.getFormat().ordinal(), width, height, minecraft, uniformHandle,
                        IrisUniformWriter.IRIS_UBO_SLOT, pIdx++, this.frameIndex + 1) == null) break;
            }
            this.prepareExecutedThisFrame = true;
        }
        for (int i = 0; i < mrtCount; i++) {
            Dx12GpuTextureView v = this.resources.intermediate(i, width, height).view();
            this.gbufferSrvHandles[i] = (v != null && !v.isClosed()) ? v.handle() : 0L;
        }
        IrisGbufferRuntime.setActiveFxSrvHandles(this.gbufferSrvHandles, mrtCount);
    }

    /** 每帧调用：在世界渲染完成、GUI 绘制之前执行光影 pass 链。 */
    public void renderFrame() {
        ShaderPack pack = ShaderPackManager.getInstance().activeIfEnabled();
        if (pack == null) { OfflineRender.abort(); if (Dx12RtScene.enabled) { Dx12RtScene.enabled = false; Dx12RtScene.clear(); } return; }
        Minecraft minecraft = Minecraft.getInstance();
        RenderTarget target = minecraft.gameRenderer.mainRenderTarget();
        if (!(target.getColorTexture() instanceof Dx12GpuTexture color) || !(target.getDepthTexture() instanceof Dx12GpuTexture depth)) return;
        Dx12CommandEncoderBackend encoder = Dx12Device.sharedEncoder();
        int width = color.getWidth(0), height = color.getHeight(0);
        if (encoder == null || width <= 0 || height <= 0) return;
        try {
            if (!pack.id().equals(this.loadedPackId)) { invalidate(); this.loadedPackId = pack.id(); }
            execute(encoder.nativeHandle(), encoder, pack, color, depth, width, height, minecraft);
            this.failureLogged = false;
        } catch (Throwable t) {
            if (!this.failureLogged) { this.failureLogged = true; LOGGER.error("[shaderpack] 执行光影失败，本帧跳过", t); }
        }
    }

    private void execute(long ctx, Dx12CommandEncoderBackend encoder, ShaderPack pack,
                         Dx12GpuTexture color, Dx12GpuTexture depth,
                         int width, int height, Minecraft minecraft) {
        ShaderPackManifest manifest = pack.manifest();
        List<ShaderPackManifest.Pass> passes = this.activePasses;
        passes.clear();
        for (ShaderPackManifest.Pass pass : manifest.passes()) if (pass.enabled()) passes.add(pass);
        if (passes.isEmpty()) return;
        long now = System.nanoTime();
        if (this.lastNanos != 0L) this.deltaSeconds = (now - this.lastNanos) / 1_000_000_000.0f;
        this.lastNanos = now;
        this.frameIndex++;
        boolean hasRaytrace = false, usesHistory = false, usesDepth0 = false, usesDepth1 = false;
        this.resources.setBufferSpecs(manifest.fxBuffers());
        int fxCount = Math.min(IrisGbufferTargets.MAX_COLORTEX,
            Math.max(manifest.intermediateCount(), IrisGbufferRuntime.maxRequiredTargets()));
        for (int i = 0; i < fxCount; i++) this.resources.intermediate(i, width, height);
        boolean preCleared = this.gbufferPreCleared, skipPrep = this.prepareExecutedThisFrame;
        this.gbufferPreCleared = false; this.prepareExecutedThisFrame = false;
        int clearableMask = 0, seenReadMask = 0; this.foldClearMask = 0;
        if (!preCleared) for (int i = 0; i < fxCount; i++) if (this.resources.clearSpec(i) != null) clearableMask |= (1 << i);
        for (ShaderPackManifest.Pass pass : passes) {
            if (pass.isRaytrace()) hasRaytrace = true;
            for (String input : pass.inputs()) {
                if ("history_color".equals(input)) usesHistory = true;
                else if ("depthtex0".equals(input)) usesDepth0 = true;
                else if ("depthtex1".equals(input)) usesDepth1 = true;
                else if (input.startsWith("fx:")) seenReadMask |= (1 << Integer.parseInt(input.substring(3).trim()));
            }
            if (!pass.isRaytrace() && !pass.isCompute() && clearableMask != 0) {
                List<String> outs = pass.outputs().isEmpty() ? (pass.output() != null ? List.of(pass.output()) : List.of()) : pass.outputs();
                for (String o : outs) {
                    if (!o.startsWith("fx:")) continue;
                    int k = Integer.parseInt(o.substring(3).trim());
                    if (k >= 0 && k < 32 && (clearableMask & (1 << k)) != 0 && (seenReadMask & (1 << k)) == 0) this.foldClearMask |= (1 << k);
                }
            }
        }
        this.compute.updateRaytracing(hasRaytrace, minecraft);
        this.resources.retainViews(color.handle(), depth.handle());
        Dx12GpuTextureView colorView = this.resources.view(color);
        Dx12GpuTextureView depthView = this.resources.view(depth);
        int sceneFormat = color.getFormat().ordinal();
        if (!preCleared) this.resources.clearConfiguredIntermediates(ctx, fxCount, width, height, this.foldClearMask);
        if (usesHistory) this.resources.ensureHistory(ctx, width, height);

        long uniformHandle = this.uniforms.ensureUniformBufferAndHandle(pack);
        int uniformBytes = pack.isIris()
            ? IrisUniformWriter.IRIS_UBO_SLOT : ShaderPackRendererShaders.UNIFORM_DATA_BYTES;

        // 自定义纹理与 Iris 回退纹理必须在第一个 BeginRenderPass 之前上传。
        this.resources.uploadPackTextures(encoder, pack, manifest, passes);
        this.resources.ensureFallbacks(encoder, passes);
        if (usesDepth0 || usesDepth1) {
            this.resources.ensureDepthConverted(ctx, pack, depth, depthView, width, height,
                usesDepth1, minecraft, uniformHandle, 0, this.frameIndex, this.deltaSeconds,
                this.pipelines, this.uniforms);
        }
        if (pack.isIris() && fxCount > 0) {
            if (IrisGbufferRuntime.isOverrideEnabled()) {
                if (this.gbufferHandles.length != fxCount) { this.gbufferHandles = new long[fxCount]; this.gbufferFormats = new int[fxCount]; }
                long[] mrtHandles = this.gbufferHandles; int[] mrtFormats = this.gbufferFormats;
                for (int i = 0; i < fxCount; i++) {
                    ShaderPackRendererTypes.Intermediate rt = this.resources.intermediate(i, width, height);
                    mrtHandles[i] = rt.texture().handle(); mrtFormats[i] = rt.format().ordinal();
                }
                IrisGbufferRuntime.setGbufferTargets(mrtHandles, mrtFormats);
            } else {
                this.resources.seedIrisColor0(ctx, pack, color, colorView, sceneFormat, width, height,
                    minecraft, uniformHandle, uniformBytes, 0, this.frameIndex, this.deltaSeconds,
                    ShaderPackRendererResources.detectPrimaryColorFx(passes), this.pipelines, this.uniforms);
            }
        }

        String lastOutput = "scene_color"; int passIndex = 0;

        if (hasRaytrace) this.compute.logRtStatsIfDue(ctx);
        for (ShaderPackManifest.Pass pass : passes) {
            if (skipPrep && isPreparePass(pass)) continue;
            if (pass.isRaytrace()) {
                passIndex = this.compute.dispatchRaytracePass(ctx, pack, pass, depthView, width, height,
                    minecraft, passIndex, this.frameIndex, this.deltaSeconds, this.resources, this.uniforms);
                lastOutput = pass.output(); continue;
            }
            if (pass.isCompute()) {
                int next = this.compute.dispatchComputePass(ctx, pack, pass,
                    color, colorView, depth, depthView, this.resources, width, height, passIndex);
                if (next < 0) return; passIndex = next; continue;
            }
            String out = runGraphicsPass(ctx, pack, pass, color, colorView, depth, depthView,
                sceneFormat, width, height, minecraft, uniformHandle, uniformBytes, passIndex, this.frameIndex);
            if (out == null) return;
            lastOutput = out; passIndex++;
        }

        if (!"scene_color".equals(lastOutput)) {
            LOGGER.debug("[shaderpack][DIAG] lastOutput={} is not scene_color, running copy pass", lastOutput);
            ShaderPackRendererTypes.Dx12TextureRef source = this.resources.resolveInput(lastOutput, color, colorView, depth, depthView);
            long pipeline = this.pipelines.copyPipeline(sceneFormat);
            if (pipeline != 0L) {
                this.singleRt[0] = color.handle(); this.loadOpPool[1][0] = 0; this.clearFlagPool[1][0] = 0;
                Dx12Native.dx12BeginRenderPass(ctx, this.singleRt, this.loadOpPool[1], this.clearFlagPool[1], null, 0L, 0, (byte) 0, 0.0, 0, 0, width, height);
                try {
                    Dx12Native.dx12SetPipeline(ctx, pipeline, false);
                    ShaderPackRendererPipelines.pushDescriptors(ctx, List.of(source), uniformHandle, 0, uniformBytes);
                    Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
                } finally { Dx12Native.dx12EndRenderPass(ctx); }
            }
        }
        if (usesHistory) this.resources.captureHistory(ctx, pack, color, colorView, sceneFormat, width, height,
            minecraft, uniformHandle, passIndex, this.frameIndex, this.deltaSeconds, this.pipelines, this.uniforms);
        if (OfflineRender.framePrepared()) this.pipelines.offlineAccumulate(ctx, pack, color, colorView, sceneFormat, width, height,
            minecraft, uniformHandle, passIndex, this.frameIndex, this.deltaSeconds, this.resources, this.uniforms);
        this.uniforms.capturePreviousCamera(minecraft);
        if (!this.firstFrameLogged) {
            this.firstFrameLogged = true;
            LOGGER.info("[shaderpack] Executed {}/{} pass(es) for '{}' (iris={})", passIndex, passes.size(), pack.id(), pack.isIris());
        }
    }

    private String runGraphicsPass(long ctx, ShaderPack pack, ShaderPackManifest.Pass pass,
            Dx12GpuTexture color, Dx12GpuTextureView colorView, Dx12GpuTexture depth, Dx12GpuTextureView depthView,
            int sceneFormat, int width, int height, Minecraft minecraft, long uniformHandle, int uniformBytes,
            int passIndex, long frameIdx) {
        List<String> outNames = pass.outputs().isEmpty()
            ? (pass.output() != null ? List.of(pass.output()) : List.of("scene_color")) : pass.outputs();
        int rtCount = Math.min(8, outNames.size()), swapCount = 0;
        if (pass.flipOutputs()) for (int r = 0; r < rtCount; r++) {
            String o = outNames.get(r);
            if (o.startsWith("fx:") && pass.inputs().contains(o)) this.swapIndices[swapCount++] = Integer.parseInt(o.substring(3).trim());
        }
        List<ShaderPackRendererTypes.Dx12TextureRef> inputs = this.passInputs; inputs.clear();
        for (String input : pass.inputs()) inputs.add(this.resources.resolveInput(input, color, colorView, depth, depthView));
        long[] rtHandles = this.rtHandlesPool[rtCount];
        int[] outputFormats = this.outFmtPool[rtCount], loadOps = this.loadOpPool[rtCount];
        byte[] clearFlags = this.clearFlagPool[rtCount]; float[] clearColors = null;
        int rtWidth = width, rtHeight = height;
        for (int r = 0; r < rtCount; r++) {
            String outName = outNames.get(r); loadOps[r] = 0; clearFlags[r] = 0;
            ShaderPackRendererTypes.Dx12TextureRef ref;
            if ("scene_color".equals(outName)) {
                ref = new ShaderPackRendererTypes.Dx12TextureRef(color, colorView, sceneFormat);
            } else {
                int fxIdx = Integer.parseInt(outName.substring(3).trim()); boolean swapped = false;
                for (int s = 0; s < swapCount; s++) if (this.swapIndices[s] == fxIdx) { swapped = true; break; }
                ref = swapped ? this.resources.intermediateAltRef(fxIdx, width, height) : this.resources.intermediateRef(fxIdx, width, height);
                if (fxIdx >= 0 && fxIdx < 32 && (this.foldClearMask & (1 << fxIdx)) != 0) {
                    ShaderPackManifest.BufferSpec spec = this.resources.clearSpec(fxIdx);
                    if (spec != null) {
                        if (clearColors == null) clearColors = this.clearColorPool[rtCount];
                        System.arraycopy(spec.clearColor(), 0, clearColors, r * 4, 4);
                        clearFlags[r] = 1; this.foldClearMask &= ~(1 << fxIdx);
                    }
                }
            }
            rtHandles[r] = ref.texture().handle(); outputFormats[r] = ref.formatOrdinal();
            if (r == 0) { rtWidth = ref.texture().getWidth(0); rtHeight = ref.texture().getHeight(0); }
        }
        long pipeline = this.pipelines.pipelineFor(pack, pass, outputFormats, inputs);
        if (pipeline == 0L) {
            LOGGER.error("[shaderpack][DIAG] pipeline==0 for composite pass '{}': inputs={}, outputs={}", pass.name(), pass.inputs(), outNames);
            return null;
        }
        int uniformOffset = this.uniforms.writeUniforms(pack, rtWidth, rtHeight, minecraft, pass.params(), passIndex, frameIdx, this.deltaSeconds);
        Dx12Native.dx12BeginRenderPass(ctx, rtHandles, loadOps, clearFlags, clearColors, 0L, 0, (byte) 0, 0.0, 0, 0, rtWidth, rtHeight);
        try {
            Dx12Native.dx12SetPipeline(ctx, pipeline, false);
            ShaderPackRendererPipelines.pushDescriptors(ctx, inputs, this.compute.ssboList(pack, pass), uniformHandle, uniformOffset, uniformBytes);
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally { Dx12Native.dx12EndRenderPass(ctx); }
        for (int s = 0; s < swapCount; s++) this.resources.swapIntermediate(this.swapIndices[s]);
        return outNames.contains("scene_color") ? "scene_color" : outNames.get(0);
    }

    private static boolean isPreparePass(ShaderPackManifest.Pass p) {
        String n = p.name();
        if (n == null || n.length() < 7 || !n.regionMatches(true, 0, "prepare", 0, 7)) return false;
        for (int i = 7; i < n.length(); i++) if (!Character.isDigit(n.charAt(i))) return false;
        return true;
    }

    static Matrix4f levelProjection(CameraRenderState camera, GameRenderState renderState) { return ShaderPackRendererUniforms.levelProjection(camera, renderState); }
    static Matrix4f applyCameraBob(Matrix4f projection, CameraRenderState camera, GameRenderState renderState) { return ShaderPackRendererUniforms.applyCameraBob(projection, camera, renderState); }

    /** 释放全部缓存（切换光影包 / 资源重载时调用）。 */
    public void invalidate() {
        OfflineRender.abort();
        IrisGbufferRuntime.invalidate();
        if (Dx12RtScene.enabled) { Dx12RtScene.enabled = false; Dx12RtScene.clear(); }
        resetCaches();
        this.loadedPackId = "";
    }

    private void resetCaches() {
        this.pipelines.clear(); this.resources.clear(); this.uniforms.close(); this.compute.clear();
        this.lastNanos = 0L; this.gbufferPreCleared = false; this.prepareExecutedThisFrame = false; this.failureLogged = false; this.firstFrameLogged = false;
    }
}
