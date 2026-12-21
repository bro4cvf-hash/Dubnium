package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Packs native {@code dx12CreateGraphicsPipeline} descriptors for {@link Dx12Device}.
 */
@Environment(EnvType.CLIENT)
final class DevicePipelineDescBuilder {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    private DevicePipelineDescBuilder() {
    }

    /**
     * 生成 D3D12 输入布局元素：仅包含顶点着色器实际声明的输入（与
     * {@link Dx12IntermediaryShaderModule#rebind} 的 attribLocation 分配
     * 完全一致），每元素 {location, binding, formatOrdinal, offset, stride, stepRate}。
     */
    private static List<int[]> buildVertexInputElements(RenderPipeline pipeline,
        List<String> vertexShaderInputs) {
        List<int[]> elements = new ArrayList<>();
        int attribLocation = 0;
        VertexFormat[] bindings = pipeline.getVertexFormatBindings();
        if (bindings == null || bindings.length == 0) {
            LOGGER.warn("[dx12-java] {}: formatBindings={} inputs={}",
                pipeline.getLocation(), bindings == null ? "null" : bindings.length, vertexShaderInputs);
            if (bindings != null) {
                for (int i = 0; i < bindings.length; i++) {
                    VertexFormat fmt = bindings[i];
                    if (fmt == null) continue;
                    StringBuilder sb = new StringBuilder();
                    for (VertexFormatElement e : fmt.getElements()) {
                        if (sb.length() > 0) sb.append(',');
                        sb.append(e.name()).append('(').append(e.format()).append(')');
                    }
                    LOGGER.warn("[dx12-java]   slot[{}] stride={} elements=[{}]", i,
                        fmt.getVertexSize(), sb);
                }
            }
        }
        for (int i = 0; i < bindings.length; i++) {
            VertexFormat format = bindings[i];
            if (format == null) continue;
            int stride = format.getVertexSize();
            int stepRate = format.getStepRate();
            for (VertexFormatElement element : format.getElements()) {
                if (!vertexShaderInputs.contains(element.name())) continue;
                int fmtOrd = element.format().ordinal();
                if (Dx12Native.LOG_VERBOSE) {
                    System.err.printf("[dx12-java] [DIAG] %s slot[%d] elem: name=%s format=%s ord=%d offset=%d stride=%d%n",
                        pipeline.getLocation(), i, element.name(), element.format(), fmtOrd, element.offset(), stride);
                }
                elements.add(new int[] {
                    attribLocation, i, fmtOrd,
                    element.offset(), stride, stepRate
                });
                attribLocation++;
            }
        }
        return elements;
    }

    /**
     * 打包原生层 {@code dx12CreateGraphicsPipeline} 的 desc（little-endian）。
     * 布局见 {@link Dx12Native#dx12CreateGraphicsPipeline} Javadoc。
     */
    static ByteBuffer buildNativeDesc(Dx12CompiledShader compiled,
        RenderPipeline pipeline, boolean flipY, boolean deferredSky) {
        byte[] vsBytes = compiled.vertexHlsl().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] psBytes = compiled.fragmentHlsl().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ColorTargetState[] colorTargets = pipeline.getColorTargetStates();
        int colorCount = colorTargets == null ? 0 : colorTargets.length;
        boolean hasDepth = deferredSky || pipeline.getDepthStencilState() != null;
        List<int[]> inputElements = buildVertexInputElements(pipeline, compiled.vertexShaderInputs());
        List<String> semanticNames = compiled.semanticNames();
        // 补齐：semanticNames 数量可能少于 inputElements（如 gui 管线 HLSL 只有 1 个输入，
        // 但顶点格式有 2 个元素）。多余的元素自动生成 TEXCOORDn 语义。
        while (semanticNames.size() < inputElements.size()) {
            semanticNames.add("TEXCOORD" + semanticNames.size());
        }
        // P21 diagnóstico: validar que semanticNames e inputElements estão alinhados após BUG-01 fix.
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] [DIAG] " + pipeline.getLocation()
                + " inputElems=" + inputElements.size()
                + " sems=" + java.util.Arrays.toString(semanticNames.toArray()));
        }
        List<Dx12BindGroupEntry> entries = compiled.entries();

        // 计算 semantic names 总字节数
        int semanticCount = semanticNames.size();
        int semanticTotalBytes = 0;
        for (String sn : semanticNames) {
            semanticTotalBytes += sn.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        }

        int size = 4 + vsBytes.length + 4 + psBytes.length;   // vsLen+vs + psLen+ps
        size += 4 + colorCount * 12;                          // colorCount + per color (int + 8 bytes)
        size += 1 + (hasDepth ? (4 + 2 + 8) : 0);             // hasDepth + depth state (incl. bias floats)
        size += 4 + 1 + 4;                                    // topology + cullEnabled + polygonMode
        size += 4 + inputElements.size() * (4 * 6);           // inputElementCount + per element
        size += 4 + semanticCount * 4 + semanticTotalBytes;   // semanticCount + per name (len+bytes)
        size += 4 + entries.size() * 2;                       // entryCount + per entry (type, register)

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vsBytes.length);
        desc.put(vsBytes);
        desc.putInt(psBytes.length);
        desc.put(psBytes);

        desc.putInt(colorCount);
        for (int i = 0; i < colorCount; i++) {
            writeColorTarget(desc, colorTargets[i]);
        }

        desc.put((byte) (hasDepth ? 1 : 0));
        String loc = pipeline.getLocation().toString();
        if (hasDepth) {
            // P31：item_cutout 继承自 ITEM_SNIPPET 的 DepthStencilState.DEFAULT（depthTest=NEVER_PASS），
            // 在有深度缓冲的 GUI atlas pass（flipY=true）中使用时，depthFunc=NEVER 导致所有 fragment
            // 深度测试失败 → 物品全黑消失。覆盖为 GREATER_EQUAL。
            DepthStencilState dss = pipeline.getDepthStencilState();
            if (deferredSky) {
                dss = SkyFarPlane.patchDepthStencilState(dss);
            } else if (flipY && (loc.contains("/item_cutout") || loc.contains("/item_translucent"))
                    && dss.depthTest() == CompareOp.NEVER_PASS) {
                dss = new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, dss.writeDepth());
                if (Dx12Native.LOG_VERBOSE) {
                    System.err.println("[dx12-java] [P31] " + loc + " depthTest: NEVER_PASS→GREATER_EQUAL (flipY)");
                    System.err.flush();
                }
            }
            writeDepthState(desc, dss);
        }

        // P31/P31c：shader Y-flip 会反转三角形绕序（CCW→CW），若仍按 CullMode=BACK 剔除，所有三角形被判为背面。
        // flipY pass 内所有管线都注入了 Y 翻转（见 Dx12ShaderCompiler），因此必须统一关闭剔除；
        // 仅按管线名匹配会漏掉 entity_solid / entity_translucent / entity_cutout_dissolve 等，
        // 表现为玩家预览人物整体消失或内外翻转。
        boolean cull = pipeline.isCull();
        boolean needsCullDisable = loc.contains("animate_sprite") || flipY;
        if (needsCullDisable) {
            cull = false;
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] [P31] cull=false for " + loc + " (flipY=" + flipY + ")");
                System.err.flush();
            }
        }
        desc.putInt(pipeline.getPrimitiveTopology().ordinal());
        desc.put((byte) (cull ? 1 : 0));
        desc.putInt(pipeline.getPolygonMode().ordinal());

        desc.putInt(inputElements.size());
        for (int[] element : inputElements) {
            desc.putInt(element[0]);  // location
            desc.putInt(element[1]);  // binding
            desc.putInt(element[2]);  // format ordinal
            desc.putInt(element[3]);  // offset
            desc.putInt(element[4]);  // stride
            desc.putInt(element[5]);  // stepRate
        }

        desc.putInt(semanticCount);
        for (String sn : semanticNames) {
            byte[] snBytes = sn.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            desc.putInt(snBytes.length);
            desc.put(snBytes);
        }

        desc.putInt(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            Dx12BindGroupEntry entry = entries.get(i);
            byte type;
            switch (entry.type()) {
                case UNIFORM_BUFFER: type = 0; break;   // CBV
                case SAMPLED_IMAGE:  type = 1; break;   // SRV + sampler
                case TEXEL_BUFFER:   type = 2; break;   // SRV (texel buffer)
                default:             type = 0; break;
            }
            desc.put(type);
            desc.put((byte) i);   // reg = 条目序号（与 HLSL shader register 一一对应）
        }
        desc.flip();
        return desc;
    }

    /**
     * 写入一个颜色目标（12 字节）。{@code null}（withUnusedColorTargetState）
     * 表示该槽位未使用：format=-1（DXGI_FORMAT_UNKNOWN）、无混合、无写入。
     * 布局：format(4) + writeMask(1) + blendEnabled(1) + blend[6]。
     */
    private static void writeColorTarget(ByteBuffer desc, @Nullable ColorTargetState state) {
        if (state == null) {
            desc.putInt(-1);
            desc.put((byte) 0);  // writeMask
            desc.put((byte) 0);  // blendEnabled
            desc.put((byte) 0);  // srcColor
            desc.put((byte) 0);  // dstColor
            desc.put((byte) 0);  // colorOp
            desc.put((byte) 0);  // srcAlpha
            desc.put((byte) 0);  // dstAlpha
            desc.put((byte) 0);  // alphaOp
            return;
        }
        desc.putInt(state.format().ordinal());
        desc.put((byte) state.writeMask());
        desc.put((byte) (state.blendFunction().isPresent() ? 1 : 0));
        if (state.blendFunction().isPresent()) {
            BlendFunction blend = state.blendFunction().get();
            desc.put((byte) blend.color().sourceFactor().ordinal());
            desc.put((byte) blend.color().destFactor().ordinal());
            desc.put((byte) blend.color().op().ordinal());
            desc.put((byte) blend.alpha().sourceFactor().ordinal());
            desc.put((byte) blend.alpha().destFactor().ordinal());
            desc.put((byte) blend.alpha().op().ordinal());
        } else {
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
        }
    }

    /** 写入深度模板状态：depthFormat + depthWrite + depthCompareOp + depthBiasScaleFactor + depthBiasConstant（深度格式固定 D32_FLOAT）。 */
    private static void writeDepthState(ByteBuffer desc, DepthStencilState state) {
        desc.putInt(GpuFormat.D32_FLOAT.ordinal());
        desc.put((byte) (state.writeDepth() ? 1 : 0));
        desc.put((byte) state.depthTest().ordinal());
        desc.putFloat(state.depthBiasScaleFactor());
        desc.putFloat(state.depthBiasConstant());
    }
}
