package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.xgdt.dx12.shaderpack.HlslIncludePreprocessor;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import com.xgdt.dx12.shaderpack.iris.IrisUniformLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Graphics pipeline cache and descriptor push helpers for {@link Dx12ShaderPackRenderer}.
 */
@Environment(EnvType.CLIENT)
final class ShaderPackRendererPipelines {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");
    private static final Pattern REGISTER_B0 = Pattern.compile("register\\s*\\(\\s*b0(?:\\s*,\\s*space\\d+)?\\s*\\)");
    private static final Pattern CMP_SAMPLER_REG = Pattern.compile(
        "SamplerComparisonState\\s+\\w+\\s*:\\s*register\\s*\\(\\s*s(\\d+)");
    private static final Pattern STD_SAMPLER_REG = Pattern.compile(
        "SamplerState\\s+\\w+\\s*:\\s*register\\s*\\(\\s*s(\\d+)");

    /** (packId, passName, outputFormat) -> native pipeline handle。 */
    private final Map<String, Long> pipelineCache = new HashMap<>();

    /** 离线渲染的累积管线（RGBA16F 输出；输入 t0=scene_color、t1=历史累积）。 */
    long accumPipeline() {
        String key = "__offline_accum__";
        Long cached = this.pipelineCache.get(key);
        if (cached != null) return cached;
        long handle = createPipeline(ShaderPackRendererShaders.FULLSCREEN_VS,
            ShaderPackRendererShaders.ACCUM_PS, new int[]{GpuFormat.RGBA16_FLOAT.ordinal()},
            ShaderPackManifest.BlendSpec.DISABLED, new int[]{3, 3}, 0, 0, false);
        this.pipelineCache.put(key, handle);
        return handle;
    }

    long customPipeline(String key, String vertexSource, String fragmentSource,
                        int[] outputFormats, int[] inputTypes) {
        Long cached = this.pipelineCache.get(key);
        if (cached != null) return cached;
        long handle = createPipeline(vertexSource, fragmentSource, outputFormats,
            ShaderPackManifest.BlendSpec.DISABLED, inputTypes, 0, 0, false);
        this.pipelineCache.put(key, handle);
        return handle;
    }

    long pipelineFor(ShaderPack pack, ShaderPackManifest.Pass pass, int format,
                     List<ShaderPackRendererTypes.Dx12TextureRef> inputs) {
        return pipelineFor(pack, pass, new int[]{format}, inputs);
    }

    long pipelineFor(ShaderPack pack, ShaderPackManifest.Pass pass, int[] outputFormats,
                     List<ShaderPackRendererTypes.Dx12TextureRef> inputs) {
        int srvBuffers = pass.srvBufferCount();
        int uavBuffers = pass.uavBufferCount();
        ShaderPackManifest.BlendSpec blend = pass.blend();
        int[] inputTypes = new int[inputs.size()];
        StringBuilder keyBuilder = new StringBuilder(pack.id()).append('|').append(pass.name())
            .append('|').append(inputs.size())
            .append('|').append(srvBuffers).append('|').append(uavBuffers)
            .append('|').append(blend.enabled()).append(':').append(blend.srcColor())
            .append(',').append(blend.dstColor()).append(',').append(blend.colorOp())
            .append(',').append(blend.srcAlpha()).append(',').append(blend.dstAlpha())
            .append(',').append(blend.alphaOp());
        for (int fmt : outputFormats) {
            keyBuilder.append("|rt:").append(fmt);
        }
        for (int i = 0; i < inputTypes.length; i++) {
            inputTypes[i] = inputs.get(i).bindingType();
            keyBuilder.append('|').append(inputTypes[i]);
        }
        String key = keyBuilder.toString();
        Long cached = this.pipelineCache.get(key);
        if (cached != null) return cached;
        String fragmentSource;
        String vertexSource;
        try {
            fragmentSource = pack.readText(pass.fragment());
            if (fragmentSource == null) throw new IllegalArgumentException("找不到片元着色器: " + pass.fragment());
            if (!pack.isVirtual(pass.fragment())) fragmentSource = HlslIncludePreprocessor.expand(pack, pass.fragment(), fragmentSource);
            if (pass.vertex() != null) {
                vertexSource = pack.readText(pass.vertex());
                if (vertexSource == null) throw new IllegalArgumentException("找不到顶点着色器: " + pass.vertex());
                if (!pack.isVirtual(pass.vertex())) vertexSource = HlslIncludePreprocessor.expand(pack, pass.vertex(), vertexSource);
            } else {
                vertexSource = ShaderPackRendererShaders.FULLSCREEN_VS;
            }
        } catch (Exception e) {
            LOGGER.error("[shaderpack] {}", e.getMessage());
            this.pipelineCache.put(key, 0L);
            return 0L;
        }
        long handle = createPipeline(vertexSource, fragmentSource, outputFormats, blend,
            inputTypes, srvBuffers, uavBuffers, pack.isIris());
        this.pipelineCache.put(key, handle);
        return handle;
    }

    long copyPipeline(int format) {
        String key = "__copy__|" + format;
        Long cached = this.pipelineCache.get(key);
        if (cached != null) return cached;
        long handle = createPipeline(ShaderPackRendererShaders.FULLSCREEN_VS,
            ShaderPackRendererShaders.COPY_PS, new int[]{format},
            ShaderPackManifest.BlendSpec.DISABLED, new int[]{3}, 0, 0, false);
        this.pipelineCache.put(key, handle);
        return handle;
    }

    private static int[] reconcileSamplerTypes(String vs, String ps, int[] inputTypes) {
        int[] types = inputTypes.clone();
        applySamplerPattern(vs, types);
        applySamplerPattern(ps, types);
        return types;
    }

    private static void applySamplerPattern(String src, int[] types) {
        if (src == null || src.isEmpty()) return;
        Matcher cmp = CMP_SAMPLER_REG.matcher(src);
        while (cmp.find()) {
            int slot = Integer.parseInt(cmp.group(1));
            if (slot >= 0 && slot < types.length) types[slot] = 8;
        }
        Matcher std = STD_SAMPLER_REG.matcher(src);
        while (std.find()) {
            int slot = Integer.parseInt(std.group(1));
            if (slot >= 0 && slot < types.length && (types[slot] == 8 || types[slot] == 9)) types[slot] = 3;
        }
    }

    /**
     * 打包 {@link Dx12Native#dx12CreateGraphicsPipeline} 的 desc（支持 1..8 MRT 与静态采样器类型 1/3/4/7/8/9/10）。
     */
    private static String prependUniformHeader(String source, boolean isIris) {
        if (!isIris) return ShaderPackRendererShaders.UNIFORM_HEADER + source;
        if (REGISTER_B0.matcher(source).find()) return source;
        if (source.contains("backed by ShaderPackUniforms")) return ShaderPackRendererShaders.UNIFORM_HEADER + source;
        return IrisUniformLayout.HLSL_CBUFFER + "\n" + source;
    }

    private static long createPipeline(String vertexSource, String fragmentSource,
                                       int[] outputFormats, ShaderPackManifest.BlendSpec blend,
                                       int[] inputTypes, int srvBufferCount, int uavBufferCount,
                                       boolean isIris) {
        String effectiveVs = (isIris && ShaderPackRendererShaders.FULLSCREEN_VS.equals(vertexSource))
            ? IrisFullscreenVsCompat.forFragment(vertexSource, fragmentSource) : vertexSource;
        String effectivePs = (isIris && !ShaderPackRendererShaders.FULLSCREEN_VS.equals(vertexSource))
            ? Dx12ShaderCompiler.alignPsInputsWithVsOutputs(effectiveVs, fragmentSource) : fragmentSource;
        byte[] vs = prependUniformHeader(effectiveVs, isIris).getBytes(StandardCharsets.UTF_8);
        byte[] ps = prependUniformHeader(effectivePs, isIris).getBytes(StandardCharsets.UTF_8);

        int colorCount = Math.max(1, Math.min(8, outputFormats.length));
        int inputCount = inputTypes.length;
        int entryCount = inputCount + srvBufferCount + uavBufferCount + 1;
        int size = 4 + vs.length + 4 + ps.length;
        size += 4 + colorCount * 12; // colorCount + N 个颜色目标
        size += 1;                   // hasDepth=0
        size += 4 + 1 + 4;           // topology / cull / polygonMode
        size += 4;                   // inputElementCount=0
        size += 4;                   // semanticCount=0
        size += 4 + entryCount * 2;  // entryCount + 每条 (type, reg)

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vs.length);
        desc.put(vs);
        desc.putInt(ps.length);
        desc.put(ps);

        desc.putInt(colorCount);
        boolean blendOn = blend != null && blend.enabled();
        for (int i = 0; i < colorCount; i++) {
            desc.putInt(outputFormats[i]);
            desc.put((byte) 0x0F); // RGBA 写掩码
            desc.put((byte) (blendOn ? 1 : 0));
            if (blendOn) {
                desc.put((byte) blend.srcColor());
                desc.put((byte) blend.dstColor());
                desc.put((byte) blend.colorOp());
                desc.put((byte) blend.srcAlpha());
                desc.put((byte) blend.dstAlpha());
                desc.put((byte) blend.alphaOp());
            } else {
                for (int b = 0; b < 6; b++) desc.put((byte) 0);
            }
        }

        desc.put((byte) 0);      // hasDepth
        desc.putInt(4);          // PrimitiveTopology.TRIANGLES
        desc.put((byte) 0);      // cull = false（全屏三角形）
        desc.putInt(0);          // PolygonMode.FILL

        desc.putInt(0);          // inputElementCount
        desc.putInt(0);          // semanticCount

        int[] samplerTypes = reconcileSamplerTypes(effectiveVs, effectivePs, inputTypes);
        desc.putInt(entryCount);
        for (int i = 0; i < inputCount; i++) {
            // 每输入采样器类型：3 = 线性/CLAMP，7 = 线性/WRAP，8 = 比较采样器等。
            desc.put((byte) samplerTypes[i]);
            desc.put((byte) i);  // t{i} / s{i}
        }
        for (int i = 0; i < srvBufferCount; i++) {
            desc.put((byte) 6);                          // 结构化 SRV（只读 SSBO）
            desc.put((byte) (inputCount + i));           // t{inputCount + i}
        }
        for (int i = 0; i < uavBufferCount; i++) {
            desc.put((byte) 5);  // UAV（可写 SSBO）
            desc.put((byte) i);  // u{i}
        }
        desc.put((byte) 0);      // CBV
        desc.put((byte) 0);      // b0

        desc.flip();
        return Dx12Native.dx12CreateGraphicsPipeline(desc);
    }

    static void pushDescriptors(long ctx, List<ShaderPackRendererTypes.Dx12TextureRef> inputs,
                                long uniformHandle, int uniformOffset) {
        pushDescriptors(ctx, inputs, List.of(), uniformHandle, uniformOffset, ShaderPackRendererShaders.UNIFORM_DATA_BYTES);
    }
    static void pushDescriptors(long ctx, List<ShaderPackRendererTypes.Dx12TextureRef> inputs,
                                long uniformHandle, int uniformOffset, int uniformBytes) {
        pushDescriptors(ctx, inputs, List.of(), uniformHandle, uniformOffset, uniformBytes);
    }
    static void pushDescriptors(long ctx, List<ShaderPackRendererTypes.Dx12TextureRef> inputs,
                                List<ShaderPackRendererTypes.SsboBinding> ssbos, long uniformHandle, int uniformOffset) {
        pushDescriptors(ctx, inputs, ssbos, uniformHandle, uniformOffset, ShaderPackRendererShaders.UNIFORM_DATA_BYTES);
    }

    private static final int MAX_CACHED_DESCRIPTORS = 32;
    private static final class DescriptorScratch {
        final int[] types, texelFormats;
        final long[] buffers, offsets, lengths, views;
        DescriptorScratch(int n) {
            this.types = new int[n]; this.texelFormats = new int[n];
            this.buffers = new long[n]; this.offsets = new long[n];
            this.lengths = new long[n]; this.views = new long[n];
        }
    }
    private static final DescriptorScratch[] DESCRIPTOR_SCRATCH = new DescriptorScratch[MAX_CACHED_DESCRIPTORS + 1];

    static void pushDescriptors(long ctx, List<ShaderPackRendererTypes.Dx12TextureRef> inputs,
                                List<ShaderPackRendererTypes.SsboBinding> ssbos,
                                long uniformHandle, int uniformOffset, int uniformBytes) {
        int count = inputs.size() + ssbos.size() + 1;
        DescriptorScratch s = (count <= MAX_CACHED_DESCRIPTORS) ? DESCRIPTOR_SCRATCH[count] : null;
        if (s == null) {
            s = new DescriptorScratch(count);
            if (count <= MAX_CACHED_DESCRIPTORS) DESCRIPTOR_SCRATCH[count] = s;
        }
        int[] types = s.types, texelFormats = s.texelFormats;
        long[] buffers = s.buffers, offsets = s.offsets, lengths = s.lengths, views = s.views;
        int i = 0;
        for (ShaderPackRendererTypes.Dx12TextureRef input : inputs) {
            types[i] = 1; buffers[i] = 0L; offsets[i] = 0L; lengths[i] = 0L; texelFormats[i] = 0;
            views[i] = input.view().handle(); i++;
        }
        // SSBO 顺序必须与 createPipeline 的 entry 顺序一致：先只读、后可写。
        for (ShaderPackRendererTypes.SsboBinding binding : ssbos) {
            if (binding.writable()) continue;
            ShaderPackRendererTypes.Ssbo ssbo = binding.ssbo();
            types[i] = 6; buffers[i] = ssbo.buffer().handle(); offsets[i] = 0L;
            lengths[i] = ssbo.byteSize(); texelFormats[i] = ssbo.stride(); views[i] = 0L; i++;
        }
        for (ShaderPackRendererTypes.SsboBinding binding : ssbos) {
            if (!binding.writable()) continue;
            ShaderPackRendererTypes.Ssbo ssbo = binding.ssbo();
            types[i] = 5; buffers[i] = ssbo.buffer().handle(); offsets[i] = 0L;
            lengths[i] = ssbo.byteSize(); texelFormats[i] = ssbo.stride(); views[i] = 0L; i++;
        }
        types[i] = 0; buffers[i] = uniformHandle; offsets[i] = uniformOffset;
        lengths[i] = uniformBytes; texelFormats[i] = 0; views[i] = 0L;
        if (!Dx12Native.dx12PushDescriptors(ctx, types, buffers, offsets, lengths, texelFormats, views)) {
            throw new IllegalStateException("dx12PushDescriptors 失败");
        }
    }

    void offlineAccumulate(long ctx, ShaderPack pack, Dx12GpuTexture color,
                           Dx12GpuTextureView colorView, int sceneFormat, int width, int height,
                           Minecraft minecraft, long uniformHandle, int passIndex,
                           long frameIndex, float deltaSeconds,
                           ShaderPackRendererResources resources,
                           ShaderPackRendererUniforms uniforms) {
        int n = OfflineRender.sampleIndex();
        int srcIndex = (n & 1) == 0 ? 6 : 7;
        int dstIndex = (n & 1) == 0 ? 7 : 6;
        ShaderPackRendererTypes.Dx12TextureRef accumDst = resources.intermediateRef(dstIndex, width, height);
        ShaderPackRendererTypes.Dx12TextureRef accumSrc = resources.intermediateRef(srcIndex, width, height);
        long pipeline = accumPipeline();
        if (pipeline == 0L) {
            OfflineRender.cancel("累积管线创建失败");
            return;
        }
        float weight = 1.0f / (n + 1);
        float reset = n == 0 ? 1.0f : 0.0f;
        int accumOffset = uniforms.writeUniforms(pack, width, height, minecraft,
            new float[]{weight, reset, 0.0f, 0.0f}, passIndex + 1, frameIndex, deltaSeconds);
        Dx12Native.dx12BeginRenderPass(ctx, new long[]{accumDst.texture().handle()},
            new int[]{0}, new byte[]{0}, null, 0L, 0, (byte) 0, 0.0, 0, 0, width, height);
        try {
            Dx12Native.dx12SetPipeline(ctx, pipeline, false);
            pushDescriptors(ctx, List.of(
                new ShaderPackRendererTypes.Dx12TextureRef(color, colorView, sceneFormat),
                accumSrc), uniformHandle, accumOffset);
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }
        long copy = copyPipeline(sceneFormat);
        if (copy == 0L) {
            OfflineRender.cancel("展示管线创建失败");
            return;
        }
        int copyOffset = uniforms.writeUniforms(pack, width, height, minecraft, null,
            passIndex + 2, frameIndex, deltaSeconds);
        Dx12Native.dx12BeginRenderPass(ctx, new long[]{color.handle()}, new int[]{0},
            new byte[]{0}, null, 0L, 0, (byte) 0, 0.0, 0, 0, width, height);
        try {
            Dx12Native.dx12SetPipeline(ctx, copy, false);
            pushDescriptors(ctx, List.of(accumDst), uniformHandle, copyOffset);
            Dx12Native.dx12Draw(ctx, 3, 1, 0, 0);
        } finally {
            Dx12Native.dx12EndRenderPass(ctx);
        }
        OfflineRender.onFrameAccumulated();
    }

    void clear() {
        for (Long h : this.pipelineCache.values()) {
            if (h != null && h != 0L) Dx12Native.dx12DestroyPipeline(h);
        }
        this.pipelineCache.clear();
    }
}
