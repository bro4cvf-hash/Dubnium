package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.pipeline.BindGroupLayout;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vulkan.glsl.ShaderCompileException;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Bind-group entry collection helper extracted from {@link Dx12ShaderCompiler}.
 */
@Environment(EnvType.CLIENT)
final class ShaderCompilerBindGroup {
    private ShaderCompilerBindGroup() {
    }

    /** 镜像官方 addToBindGroup：按 shader 声明的 UBO/sampler 顺序收集绑定。 */
    static void addToBindGroup(List<Dx12BindGroupEntry> entries,
        Dx12IntermediaryShaderModule shader, RenderPipeline pipeline) throws ShaderCompileException {
        List<BindGroupLayout.UniformDescription> flatUniforms =
            BindGroupLayout.flattenUniforms(pipeline.getBindGroupLayouts());
        List<String> flatSamplers = null;
        for (Dx12IntermediaryShaderModule.SpvUniformBuffer buffer : shader.uniformBuffers()) {
            String name = buffer.name();
            if (findUniform(flatUniforms, name) == null) {
                System.err.printf("[dx12-java] addToBindGroup: uniform '%s' not found in %s%n",
                    name, pipeline.getLocation());
                throw new ShaderCompileException("Unable to find shader defined uniform (" + name + ")");
            }
            if (hasBindGroupEntry(entries, Dx12BindGroupEntry.Type.UNIFORM_BUFFER, name)) continue;
            entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.UNIFORM_BUFFER, name, null));
        }
        for (Dx12IntermediaryShaderModule.SpvSampler sampler : shader.samplers()) {
            String name = sampler.name();
            BindGroupLayout.UniformDescription uniformDescription = findUniform(flatUniforms, name);
            if (uniformDescription != null) {
                if (sampler.dimensions() != 5) {
                    System.err.printf("[dx12-java] addToBindGroup: UTB '%s' in %s has dim %d (expected 5)%n",
                        name, pipeline.getLocation(), sampler.dimensions());
                    throw new ShaderCompileException("UTB (" + name + ") must have type of SpvDimBuffer");
                }
                if (hasBindGroupEntry(entries, Dx12BindGroupEntry.Type.TEXEL_BUFFER, name)) continue;
                entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.TEXEL_BUFFER, name,
                    uniformDescription.gpuFormat()));
                continue;
            }
            if (flatSamplers == null) {
                flatSamplers = BindGroupLayout.flattenSamplers(pipeline.getBindGroupLayouts());
            }
            if (!flatSamplers.contains(name)) {
                System.err.printf("[dx12-java] addToBindGroup: sampler '%s' not found in %s%n",
                    name, pipeline.getLocation());
                throw new ShaderCompileException("Unable to find shader defined uniform (" + name + ")");
            }
            if (sampler.dimensions() != 1 && sampler.dimensions() != 3) {
                System.err.printf("[dx12-java] addToBindGroup: sampled texture '%s' in %s has dim %d (expected 1 or 3)%n",
                    name, pipeline.getLocation(), sampler.dimensions());
                throw new ShaderCompileException(
                    "Sampled texture (" + name + ") must have type of SpvDim2D or SpvDimCube");
            }
            if (hasBindGroupEntry(entries, Dx12BindGroupEntry.Type.SAMPLED_IMAGE, name)) continue;
            entries.add(new Dx12BindGroupEntry(Dx12BindGroupEntry.Type.SAMPLED_IMAGE, name, null));
        }
    }

    private static BindGroupLayout.UniformDescription findUniform(
        List<BindGroupLayout.UniformDescription> uniforms, String name) {
        for (int i = 0, n = uniforms.size(); i < n; i++) {
            BindGroupLayout.UniformDescription d = uniforms.get(i);
            if (d.name().equals(name)) {
                return d;
            }
        }
        return null;
    }

    private static boolean hasBindGroupEntry(
        List<Dx12BindGroupEntry> entries, Dx12BindGroupEntry.Type type, String name) {
        for (int i = 0, n = entries.size(); i < n; i++) {
            Dx12BindGroupEntry e = entries.get(i);
            if (e.type() == type && e.name().equals(name)) {
                return true;
            }
        }
        return false;
    }
}
