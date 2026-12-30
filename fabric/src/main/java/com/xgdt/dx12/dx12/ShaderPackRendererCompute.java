package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.xgdt.dx12.shaderpack.HlslIncludePreprocessor;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Compute pipeline, SSBO cache, and DXR raytrace pass helpers for {@link Dx12ShaderPackRenderer}.
 */
@Environment(EnvType.CLIENT)
final class ShaderPackRendererCompute {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");

    /** (packId, passName) -> native compute pipeline handle。 */
    private final Map<String, Long> computeCache = new HashMap<>();
    /** (packId, passName, bufferName) -> 结构化缓冲（SSBO）。 */
    private final Map<String, ShaderPackRendererTypes.Ssbo> ssboCache = new HashMap<>();
    private long rtStatsLastNanos;

    void logRtStatsIfDue(long ctx) {
        Dx12Native.dx12RtBuildScene(ctx);
        // 按时间节流：菜单/暂停时帧率可达数千，按帧计数会瞬间刷屏。
        long nowNanos = System.nanoTime();
        if (nowNanos - this.rtStatsLastNanos >= 3_000_000_000L) {
            this.rtStatsLastNanos = nowNanos;
            LOGGER.info("[shaderpack] RT stats: {} | {}", Dx12Native.dx12RtStats(),
                Dx12RtScene.debugSummary());
        }
    }

    /**
     * 光影包是否含光追 pass 发生变化时，开关世界几何捕获。
     *
     * <p>从关到开时已建好的区块不会重新上传，所以让原版丢弃并重编译全部 section；
     * 该调用推迟到下一个客户端 tick，避免在渲染中途重建 ViewArea。
     */
    void updateRaytracing(boolean raytrace, Minecraft minecraft) {
        if (raytrace == Dx12RtScene.enabled) {
            return;
        }
        Dx12RtScene.enabled = raytrace;
        Dx12RtScene.clear();
        LOGGER.info("[shaderpack] 光追世界几何 {}", raytrace ? "开启（重建全部区块几何）" : "关闭");
        if (!raytrace || minecraft.level == null) {
            return;
        }
        minecraft.execute(() -> {
            if (Dx12RtScene.enabled && minecraft.level != null) {
                LOGGER.info("[shaderpack] 光追开启：重建全部区块几何（invalidateCompiledGeometry）");
                minecraft.levelRenderer.invalidateCompiledGeometry(minecraft.level,
                    minecraft.options, minecraft.gameRenderer.mainCamera(),
                    minecraft.getBlockColors());
            }
        });
    }

    /** 录一次 DispatchRays：深度重建世界位置 → 太阳阴影可见性写入 fx:N。 */
    int dispatchRaytracePass(long ctx, ShaderPack pack, ShaderPackManifest.Pass pass,
                             Dx12GpuTextureView depthView, int width, int height,
                             Minecraft minecraft, int passIndex, long frameIndex, float deltaSeconds,
                             ShaderPackRendererResources resources,
                             ShaderPackRendererUniforms uniforms) {
        if (pass.outputTargetIndex() < 0) {
            LOGGER.warn("[shaderpack] raytrace pass '{}' 的 output 必须是 fx:N（当前 {}）",
                pass.name(), pass.output());
            return passIndex;
        }
        ShaderPackRendererTypes.Dx12TextureRef output =
            resources.intermediateRef(pass.outputTargetIndex(), width, height);
        int uniformOffset = uniforms.writeUniforms(pack, width, height, minecraft,
            pass.params(), passIndex, frameIndex, deltaSeconds);
        boolean ok = Dx12Native.dx12RtDispatch(ctx, depthView.handle(), output.texture().handle(),
            uniforms.handle(), uniformOffset, width, height);
        if (!ok) {
            // 光追没跑（DXR 不可用 / 尚无 TLAS）：把输出清成“全受光”，
            // 否则 final 会采样到上一帧甚至未初始化的内容。
            Dx12Native.dx12ClearColorTexture(ctx, output.texture().handle(), 1.0f, 1.0f, 1.0f, 1.0f);
            if (Dx12Native.LOG_VERBOSE) {
                LOGGER.warn("[shaderpack] raytrace pass '{}' 未执行（DXR 不可用或场景为空）",
                    pass.name());
            }
        }
        return passIndex + 1;
    }

    /**
     * 录一次 compute dispatch（{@code cs_5_1}）。
     *
     * <p>根签名由 native 固定：{@code b0} = 4 个 32bit root constants（{@code PassParams}
     * 的位模式，着色器用 {@code asfloat()} 取回），随后一张描述符表
     * （{@code StructuredBuffer} 占 {@code t0..}，{@code RWStructuredBuffer} 占 {@code u0..}）。
     * SSBO 按 manifest 声明顺序分配并按 (pack, pass, buffer) 缓存，跨帧保留内容。
     *
     * @return 下一个 pass 的 uniform 槽位索引；{@code -1} 表示失败（本帧链中止）
     */
    int dispatchComputePass(long ctx, ShaderPack pack, ShaderPackManifest.Pass pass,
                            Dx12GpuTexture color, Dx12GpuTextureView colorView,
                            Dx12GpuTexture depth, Dx12GpuTextureView depthView,
                            ShaderPackRendererResources resources,
                            int width, int height, int passIndex) {
        long pipeline = computePipelineFor(pack, pass);
        if (pipeline == 0L) {
            LOGGER.error("[shaderpack] compute pass '{}' 管线创建失败（{}）",
                pass.name(), pass.fragment());
            return -1;
        }
        List<ShaderPackManifest.BufferDecl> decls = pass.buffers();
        int texSrvCount = pass.inputs().size();
        int srvCount = texSrvCount + pass.srvBufferCount();
        int outputIdx = pass.outputTargetIndex();
        if (pass.output() != null && outputIdx < 0) {
            LOGGER.warn("[shaderpack] compute pass '{}' 的 output 必须是 fx:N（当前 {}），忽略",
                pass.name(), pass.output());
        }
        int texUavCount = outputIdx >= 0 ? 1 : 0;
        int uavCount = texUavCount + pass.uavBufferCount();
        if (srvCount + uavCount == 0) {
            LOGGER.warn("[shaderpack] compute pass '{}' 未声明 buffers/inputs/output，跳过", pass.name());
            return passIndex;
        }
        long[] srvBuffers = new long[srvCount];
        int[] srvCounts = new int[srvCount];
        int[] srvStrides = new int[srvCount];
        long[] srvViews = texSrvCount > 0 ? new long[srvCount] : null;
        int s = 0;
        for (String input : pass.inputs()) {
            srvViews[s++] = resources.resolveInput(input, color, colorView, depth, depthView)
                .view().handle();
        }
        long[] uavBuffers = new long[uavCount];
        int[] uavCounts = new int[uavCount];
        int[] uavStrides = new int[uavCount];
        long[] uavViews = texUavCount > 0 ? new long[uavCount] : null;
        int u = 0;
        if (texUavCount > 0) {
            uavViews[u++] = resources.intermediateRef(outputIdx, width, height).view().handle();
        }
        for (ShaderPackManifest.BufferDecl decl : decls) {
            ShaderPackRendererTypes.Ssbo ssbo = ssbo(pack, pass, decl);
            if (decl.unordered()) {
                uavBuffers[u] = ssbo.buffer().handle();
                uavCounts[u] = ssbo.count();
                uavStrides[u] = ssbo.stride();
                u++;
            } else {
                srvBuffers[s] = ssbo.buffer().handle();
                srvCounts[s] = ssbo.count();
                srvStrides[s] = ssbo.stride();
                s++;
            }
        }
        float[] params = pass.params();
        int[] constants = new int[4];
        for (int i = 0; i < 4; i++) {
            constants[i] = Float.floatToRawIntBits(params[i]);
        }
        int[] groups = pass.groups();
        int groupX = groups[0];
        int groupY = groups[1];
        int groupZ = groups[2];
        if (groupX <= 0 && groupY <= 0 && groupZ <= 0) {
            groupX = (width + 63) / 64;
            groupY = (height + 63) / 64;
            groupZ = 1;
        }
        String error = Dx12Native.dx12DispatchCompute(ctx, pipeline, constants,
            srvBuffers, new int[srvCount], srvCounts, srvStrides, srvViews,
            uavBuffers, new int[uavCount], uavCounts, uavStrides, uavViews,
            Math.max(1, groupX), Math.max(1, groupY), Math.max(1, groupZ));
        if (error != null) {
            LOGGER.error("[shaderpack] compute pass '{}' 失败: {}", pass.name(), error);
            return -1;
        }
        return passIndex + 1;
    }

    /** compute 管线缓存（键 = pack + pass；SSBO 布局变了必须重新加载光影包）。 */
    private long computePipelineFor(ShaderPack pack, ShaderPackManifest.Pass pass) {
        String key = pack.id() + "|cs|" + pass.name();
        Long cached = this.computeCache.get(key);
        if (cached != null) {
            return cached;
        }
        long handle;
        try {
            String source = pack.readText(pass.fragment());
            if (source == null || source.isBlank()) {
                throw new IllegalArgumentException("找不到 compute 着色器: " + pass.fragment());
            }
            if (!pack.isVirtual(pass.fragment())) {
                source = HlslIncludePreprocessor.expand(pack, pass.fragment(), source);
            }
            int srvCount = pass.inputs().size() + pass.srvBufferCount();
            int uavCount = (pass.outputTargetIndex() >= 0 ? 1 : 0) + pass.uavBufferCount();
            handle = Dx12Native.dx12CreateComputePipeline(
                source.getBytes(StandardCharsets.UTF_8), srvCount, uavCount, 4);
        } catch (Throwable t) {
            LOGGER.error("[shaderpack] compute 管线 '{}' 编译失败", pass.name(), t);
            handle = 0L;
        }
        this.computeCache.put(key, handle);
        return handle;
    }

    /**
     * 把 pass 声明的 {@code buffers} 映射成缓存中的 SSBO（顺序 = 声明顺序）。
     *
     * <p>绑定模式必须取自<b>本 pass 的声明</b>，不能用缓存对象的 {@code unordered}：
     * 同一块缓冲在 compute pass 里是 UAV、在后续 composite pass 里只是只读 SRV，
     * 沿用一个标志会让描述符表与根签名错位（native 侧直接崩）。
     */
    List<ShaderPackRendererTypes.SsboBinding> ssboList(ShaderPack pack, ShaderPackManifest.Pass pass) {
        List<ShaderPackManifest.BufferDecl> decls = pass.buffers();
        if (decls.isEmpty()) {
            return List.of();
        }
        List<ShaderPackRendererTypes.SsboBinding> result = new ArrayList<>(decls.size());
        for (ShaderPackManifest.BufferDecl decl : decls) {
            result.add(new ShaderPackRendererTypes.SsboBinding(ssbo(pack, pass, decl), decl.unordered()));
        }
        return result;
    }

    /**
     * 按 (pack, buffer 名) 分配 / 复用结构化缓冲。
     *
     * <p>键里<b>不带 pass 名</b>：compute pass 写入的 SSBO 必须能被后续 composite pass
     * 以只读方式读到，同一个名字在整包内共享同一块资源。若先被声明成只读（UPLOAD 堆）、
     * 之后又被 compute 以 UAV 引用，则重建为带 {@code kBufferUsageUav} 的 DEFAULT 堆缓冲。
     */
    private ShaderPackRendererTypes.Ssbo ssbo(ShaderPack pack, ShaderPackManifest.Pass pass,
                                              ShaderPackManifest.BufferDecl decl) {
        String key = pack.id() + "|buf|" + decl.name();
        ShaderPackRendererTypes.Ssbo cached = this.ssboCache.get(key);
        if (cached != null && cached.stride() == decl.stride() && cached.count() == decl.count()
            && (!decl.unordered() || cached.unordered())) {
            return cached;
        }
        // UAV 必须 DEFAULT 堆（不可 map）；只读 SSBO 放 UPLOAD 堆，方便包初始化数据。
        int usage = decl.unordered()
            ? ShaderPackRendererShaders.BUFFER_USAGE_UAV : GpuBuffer.USAGE_MAP_WRITE;
        Dx12GpuBuffer buffer = new Dx12GpuBuffer(usage, decl.byteSize());
        ShaderPackRendererTypes.Ssbo created =
            new ShaderPackRendererTypes.Ssbo(buffer, decl.stride(), decl.count(), decl.unordered());
        if (cached != null) {
            cached.close();
        }
        this.ssboCache.put(key, created);
        return created;
    }

    void clear() {
        for (Long handle : this.computeCache.values()) {
            if (handle != null && handle != 0L) {
                Dx12Native.dx12DestroyComputePipeline(handle);
            }
        }
        this.computeCache.clear();
        for (ShaderPackRendererTypes.Ssbo ssbo : this.ssboCache.values()) {
            ssbo.close();
        }
        this.ssboCache.clear();
    }
}
