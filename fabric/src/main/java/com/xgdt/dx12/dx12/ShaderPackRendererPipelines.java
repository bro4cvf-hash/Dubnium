package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManifest;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Graphics pipeline cache and descriptor push helpers for {@link Dx12ShaderPackRenderer}.
 */
@Environment(EnvType.CLIENT)
final class ShaderPackRendererPipelines {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12-shaderpack");

    /** (packId, passName, outputFormat) -> native pipeline handle。 */
    private final Map<String, Long> pipelineCache = new HashMap<>();

    /** 离线渲染的累积管线（RGBA16F 输出；输入 t0=scene_color、t1=历史累积）。 */
    long accumPipeline() {
        String key = "__offline_accum__";
        Long cached = this.pipelineCache.get(key);
        if (cached != null) {
            return cached;
        }
        long handle = createPipeline(ShaderPackRendererShaders.FULLSCREEN_VS,
            ShaderPackRendererShaders.ACCUM_PS, GpuFormat.RGBA16_FLOAT.ordinal(),
            new int[]{3, 3}, 0, 0);
        this.pipelineCache.put(key, handle);
        return handle;
    }

    long pipelineFor(ShaderPack pack, ShaderPackManifest.Pass pass, int format,
                     List<ShaderPackRendererTypes.Dx12TextureRef> inputs) {
        int srvBuffers = pass.srvBufferCount();
        int uavBuffers = pass.uavBufferCount();
        int[] inputTypes = new int[inputs.size()];
        StringBuilder keyBuilder = new StringBuilder(pack.id()).append('|').append(pass.name())
            .append('|').append(format).append('|').append(inputs.size())
            .append('|').append(srvBuffers).append('|').append(uavBuffers);
        for (int i = 0; i < inputTypes.length; i++) {
            inputTypes[i] = inputs.get(i).bindingType();
            // 采样器类型必须进缓存键：同为 1 个输入，type 3（CLAMP）与 7（WRAP）
            // 是不同的根签名/静态采样器组合，否则会互相撞键。
            keyBuilder.append('|').append(inputTypes[i]);
        }
        String key = keyBuilder.toString();
        Long cached = this.pipelineCache.get(key);
        if (cached != null) {
            return cached;
        }
        String fragmentSource;
        String vertexSource;
        try {
            fragmentSource = pack.readText(pass.fragment());
            if (fragmentSource == null) {
                throw new IllegalArgumentException("找不到片元着色器: " + pass.fragment());
            }
            if (pass.vertex() != null) {
                vertexSource = pack.readText(pass.vertex());
                if (vertexSource == null) {
                    throw new IllegalArgumentException("找不到顶点着色器: " + pass.vertex());
                }
            } else {
                vertexSource = ShaderPackRendererShaders.FULLSCREEN_VS;
            }
        } catch (Exception e) {
            LOGGER.error("[shaderpack] {}", e.getMessage());
            this.pipelineCache.put(key, 0L);
            return 0L;
        }
        long handle = createPipeline(vertexSource, fragmentSource, format, inputTypes,
            srvBuffers, uavBuffers);
        this.pipelineCache.put(key, handle);
        return handle;
    }

    long copyPipeline(int format) {
        String key = "__copy__|" + format;
        Long cached = this.pipelineCache.get(key);
        if (cached != null) {
            return cached;
        }
        long handle = createPipeline(ShaderPackRendererShaders.FULLSCREEN_VS,
            ShaderPackRendererShaders.COPY_PS, format, new int[]{3}, 0, 0);
        this.pipelineCache.put(key, handle);
        return handle;
    }

    /**
     * 打包 {@link Dx12Native#dx12CreateGraphicsPipeline} 的 desc：
     * 纹理 SRV {@code t0..tN-1}（type=3：线性 + CLAMP 静态采样器）→ 结构化 SRV
     * （type=6，{@code t} 从 {@code tN} 继续编号）→ UAV（type=5，{@code u0..}）
     * → CBV {@code b0}。描述符表槽位按本顺序稠密排列，与 native 的
     * {@code D3D12_DESCRIPTOR_RANGE_OFFSET_APPEND} 一致。
     */
    private static long createPipeline(String vertexSource, String fragmentSource, int format,
                                       int[] inputTypes, int srvBufferCount, int uavBufferCount) {
        byte[] vs = (ShaderPackRendererShaders.UNIFORM_HEADER + vertexSource)
            .getBytes(StandardCharsets.UTF_8);
        byte[] ps = (ShaderPackRendererShaders.UNIFORM_HEADER + fragmentSource)
            .getBytes(StandardCharsets.UTF_8);

        int inputCount = inputTypes.length;
        int entryCount = inputCount + srvBufferCount + uavBufferCount + 1;
        int size = 4 + vs.length + 4 + ps.length;
        size += 4 + 12;             // colorCount=1 + 一个颜色目标
        size += 1;                  // hasDepth=0
        size += 4 + 1 + 4;          // topology / cull / polygonMode
        size += 4;                  // inputElementCount=0
        size += 4;                  // semanticCount=0
        size += 4 + entryCount * 2; // entryCount + 每条 (type, reg)

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vs.length);
        desc.put(vs);
        desc.putInt(ps.length);
        desc.put(ps);

        desc.putInt(1);
        desc.putInt(format);
        desc.put((byte) 0x0F);   // RGBA 写掩码
        desc.put((byte) 0);      // blendEnabled
        for (int i = 0; i < 6; i++) {
            desc.put((byte) 0);  // blend 参数
        }

        desc.put((byte) 0);      // hasDepth
        desc.putInt(4);          // PrimitiveTopology.TRIANGLES
        desc.put((byte) 0);      // cull = false（全屏三角形）
        desc.putInt(0);          // PolygonMode.FILL

        desc.putInt(0);          // inputElementCount
        desc.putInt(0);          // semanticCount

        desc.putInt(entryCount);
        for (int i = 0; i < inputCount; i++) {
            // 每输入采样器类型：3 = 线性/CLAMP，7 = 线性/WRAP（3D 噪声卷）等。
            desc.put((byte) inputTypes[i]);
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
        pushDescriptors(ctx, inputs, List.of(), uniformHandle, uniformOffset);
    }

    static void pushDescriptors(long ctx, List<ShaderPackRendererTypes.Dx12TextureRef> inputs,
                                List<ShaderPackRendererTypes.SsboBinding> ssbos,
                                long uniformHandle, int uniformOffset) {
        int count = inputs.size() + ssbos.size() + 1;
        int[] types = new int[count];
        long[] buffers = new long[count];
        long[] offsets = new long[count];
        long[] lengths = new long[count];
        int[] texelFormats = new int[count];
        long[] views = new long[count];
        int i = 0;
        for (ShaderPackRendererTypes.Dx12TextureRef input : inputs) {
            types[i] = 1;
            views[i] = input.view().handle();
            i++;
        }
        // SSBO 顺序必须与 createPipeline 的 entry 顺序一致：先只读、后可写。
        for (ShaderPackRendererTypes.SsboBinding binding : ssbos) {
            if (binding.writable()) {
                continue;
            }
            ShaderPackRendererTypes.Ssbo ssbo = binding.ssbo();
            types[i] = 6;
            buffers[i] = ssbo.buffer().handle();
            lengths[i] = ssbo.byteSize();
            texelFormats[i] = ssbo.stride();
            i++;
        }
        for (ShaderPackRendererTypes.SsboBinding binding : ssbos) {
            if (!binding.writable()) {
                continue;
            }
            ShaderPackRendererTypes.Ssbo ssbo = binding.ssbo();
            types[i] = 5;
            buffers[i] = ssbo.buffer().handle();
            lengths[i] = ssbo.byteSize();
            texelFormats[i] = ssbo.stride();
            i++;
        }
        types[i] = 0;
        buffers[i] = uniformHandle;
        offsets[i] = uniformOffset;
        lengths[i] = ShaderPackRendererShaders.UNIFORM_DATA_BYTES;
        if (!Dx12Native.dx12PushDescriptors(ctx, types, buffers, offsets, lengths,
            texelFormats, views)) {
            throw new IllegalStateException("dx12PushDescriptors 失败");
        }
    }

    void clear() {
        for (Long handle : this.pipelineCache.values()) {
            if (handle != null && handle != 0L) {
                Dx12Native.dx12DestroyPipeline(handle);
            }
        }
        this.pipelineCache.clear();
    }
}
