package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * Packs native {@code dx12CreateGraphicsPipeline} descriptors from a
 * {@link Dx12CompiledRenderPipeline.VariantInputs} snapshot (MC 26.3 RenderPearl).
 */
@Environment(EnvType.CLIENT)
final class DevicePipelineDescBuilder {
    private DevicePipelineDescBuilder() {
    }

    private static List<int[]> buildVertexInputElements(
        List<BackendRenderPipeline.CreateInfo.VertexBuffer> vertexBuffers,
        List<BackendRenderPipeline.CreateInfo.AttribBinding> attribBindings) {
        int maxSlot = -1;
        for (BackendRenderPipeline.CreateInfo.VertexBuffer vb : vertexBuffers) {
            if (vb.bufferSlot() > maxSlot) {
                maxSlot = vb.bufferSlot();
            }
        }
        int[] strides = new int[maxSlot + 1];
        int[] stepRates = new int[maxSlot + 1];
        for (BackendRenderPipeline.CreateInfo.VertexBuffer vb : vertexBuffers) {
            strides[vb.bufferSlot()] = vb.stride();
            stepRates[vb.bufferSlot()] = vb.stepRate();
        }
        List<int[]> elements = new ArrayList<>(attribBindings.size());
        for (BackendRenderPipeline.CreateInfo.AttribBinding ab : attribBindings) {
            int slot = ab.bufferSlot();
            int stride = (slot >= 0 && slot < strides.length) ? strides[slot] : 0;
            int stepRate = (slot >= 0 && slot < stepRates.length) ? stepRates[slot] : 0;
            elements.add(new int[] {
                ab.location(),
                slot,
                ab.format().ordinal(),
                ab.offset(),
                stride,
                stepRate
            });
        }
        return elements;
    }

    /**
     * Packs the little-endian descriptor expected by {@code Dx12Native.dx12CreateGraphicsPipeline}.
     */
    static ByteBuffer buildNativeDesc(Dx12CompiledRenderPipeline.VariantInputs inputs,
        String vertexHlsl, String fragmentHlsl, boolean flipY, boolean deferredSky) {
        byte[] vsBytes = vertexHlsl.getBytes(StandardCharsets.UTF_8);
        byte[] psBytes = fragmentHlsl.getBytes(StandardCharsets.UTF_8);
        List<ColorTargetState> colorTargets = inputs.colorTargets;
        int colorCount = colorTargets.size();
        boolean hasDepth = deferredSky || inputs.depthStencilState != null;
        List<int[]> inputElements = buildVertexInputElements(inputs.vertexBuffers, inputs.attribBindings);
        List<String> semanticNames = new ArrayList<>(inputs.semanticNames);
        while (semanticNames.size() < inputElements.size()) {
            semanticNames.add("TEXCOORD" + semanticNames.size());
        }
        List<BindGroupLayout.UniformDescription> uniforms = inputs.uniforms;
        int entryCount = uniforms.size() + (inputs.pushConstantSlot >= 0 ? 1 : 0);

        int semanticCount = semanticNames.size();
        int semanticTotalBytes = 0;
        for (String sn : semanticNames) {
            semanticTotalBytes += sn.getBytes(StandardCharsets.UTF_8).length;
        }

        int size = 4 + vsBytes.length + 4 + psBytes.length;
        size += 4 + colorCount * 12;
        size += 1 + (hasDepth ? (4 + 2 + 8) : 0);
        size += 4 + 1 + 4;
        size += 4 + inputElements.size() * (4 * 6);
        size += 4 + semanticCount * 4 + semanticTotalBytes;
        size += 4 + entryCount * 2;

        ByteBuffer desc = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);
        desc.putInt(vsBytes.length);
        desc.put(vsBytes);
        desc.putInt(psBytes.length);
        desc.put(psBytes);

        desc.putInt(colorCount);
        for (int i = 0; i < colorCount; i++) {
            writeColorTarget(desc, colorTargets.get(i));
        }

        desc.put((byte) (hasDepth ? 1 : 0));
        String loc = inputs.name;
        if (hasDepth) {
            DepthStencilState dss = inputs.depthStencilState != null
                ? inputs.depthStencilState
                : DepthStencilState.DEFAULT;
            if (deferredSky) {
                dss = SkyFarPlane.patchDepthStencilState(dss);
            } else if (flipY && (loc.contains("/item_cutout") || loc.contains("/item_translucent"))
                && dss.depthTest() == CompareOp.NEVER_PASS) {
                dss = new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, dss.writeDepth());
            }
            writeDepthState(desc, dss);
        }

        boolean cull = inputs.cull;
        if (loc.contains("animate_sprite") || flipY) {
            cull = false;
        }
        desc.putInt(inputs.topology.ordinal());
        desc.put((byte) (cull ? 1 : 0));
        desc.putInt(inputs.polygonMode.ordinal());

        desc.putInt(inputElements.size());
        for (int[] element : inputElements) {
            desc.putInt(element[0]);
            desc.putInt(element[1]);
            desc.putInt(element[2]);
            desc.putInt(element[3]);
            desc.putInt(element[4]);
            desc.putInt(element[5]);
        }

        desc.putInt(semanticCount);
        for (String sn : semanticNames) {
            byte[] snBytes = sn.getBytes(StandardCharsets.UTF_8);
            desc.putInt(snBytes.length);
            desc.put(snBytes);
        }

        desc.putInt(entryCount);
        for (int i = 0; i < uniforms.size(); i++) {
            UniformType ut = uniforms.get(i).type();
            byte type = switch (ut) {
                case UNIFORM_BUFFER -> (byte) 0;
                case COMBINED_IMAGE_SAMPLER -> (byte) 1;
                case TEXEL_BUFFER -> (byte) 2;
            };
            desc.put(type);
            desc.put((byte) i);
        }
        if (inputs.pushConstantSlot >= 0) {
            desc.put((byte) 0); // CBV for push constant slice
            desc.put((byte) inputs.pushConstantSlot);
        }
        desc.flip();
        return desc;
    }

    private static void writeColorTarget(ByteBuffer desc, @Nullable ColorTargetState state) {
        if (state == null) {
            desc.putInt(-1);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
            desc.put((byte) 0);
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

    private static void writeDepthState(ByteBuffer desc, DepthStencilState state) {
        desc.putInt(GpuFormat.D32_FLOAT.ordinal());
        desc.put((byte) (state.writeDepth() ? 1 : 0));
        desc.put((byte) state.depthTest().ordinal());
        desc.putFloat(state.depthBiasScaleFactor());
        desc.putFloat(state.depthBiasConstant());
    }
}
