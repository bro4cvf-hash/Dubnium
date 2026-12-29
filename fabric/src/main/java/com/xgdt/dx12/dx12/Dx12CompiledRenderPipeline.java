package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PolygonMode;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import java.nio.ByteBuffer;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * DX12 compiled render pipeline implementing MC 26.3's {@link BackendRenderPipeline}.
 *
 * <p>Holds the default native {@code Dx12Pipeline*} handle plus lazily compiled
 * {@code flipY} (offscreen GUI atlas/PIP) and {@code deferredSky} (reverse-Z far-plane
 * clamp) variants derived from an immutable {@link VariantInputs} snapshot captured
 * before {@code PipelineBuilder} closes the temporary {@code SpvModule}s.
 */
@Environment(EnvType.CLIENT)
public final class Dx12CompiledRenderPipeline implements BackendRenderPipeline {
    private final String name;
    private final long defaultHandle;
    private volatile long flipYHandle;
    private volatile long deferredSkyHandle;
    private volatile boolean closed;

    private final @Nullable VariantInputs variantInputs;
    private final boolean hasDepthStencilState;
    private final int[] vertexStrides;
    private final int[] bindingTypes;
    private final String[] bindingNames;
    private final int[] texelFormatOrdinals;
    private final boolean hasTexelBuffer;
    private final int pushConstantsSize;
    private final int pushConstantSlot;

    static final class VariantInputs {
        final String name;
        final String rawVertHlsl;
        final String rawFragHlsl;
        final List<String> semanticNames;
        final List<ColorTargetState> colorTargets;
        final @Nullable DepthStencilState depthStencilState;
        final PrimitiveTopology topology;
        final boolean cull;
        final PolygonMode polygonMode;
        final List<BackendRenderPipeline.CreateInfo.VertexBuffer> vertexBuffers;
        final List<BackendRenderPipeline.CreateInfo.AttribBinding> attribBindings;
        final List<BindGroupLayout.UniformDescription> uniforms;
        final int pushConstantsSize;
        final int pushConstantSlot;

        private VariantInputs(String name, String rawVertHlsl, String rawFragHlsl,
            List<String> semanticNames, List<ColorTargetState> colorTargets,
            @Nullable DepthStencilState depthStencilState, PrimitiveTopology topology,
            boolean cull, PolygonMode polygonMode,
            List<BackendRenderPipeline.CreateInfo.VertexBuffer> vertexBuffers,
            List<BackendRenderPipeline.CreateInfo.AttribBinding> attribBindings,
            List<BindGroupLayout.UniformDescription> uniforms,
            int pushConstantsSize, int pushConstantSlot) {
            this.name = name;
            this.rawVertHlsl = rawVertHlsl;
            this.rawFragHlsl = rawFragHlsl;
            this.semanticNames = semanticNames;
            this.colorTargets = colorTargets;
            this.depthStencilState = depthStencilState;
            this.topology = topology;
            this.cull = cull;
            this.polygonMode = polygonMode;
            this.vertexBuffers = vertexBuffers;
            this.attribBindings = attribBindings;
            this.uniforms = uniforms;
            this.pushConstantsSize = pushConstantsSize;
            this.pushConstantSlot = pushConstantSlot;
        }

        static VariantInputs capture(BackendRenderPipeline.CreateInfo info,
            String rawVertHlsl, String rawFragHlsl, List<String> semanticNames) {
            List<BindGroupLayout.UniformDescription> uniforms = List.copyOf(info.uniforms());
            int pcSize = info.pushConstantsSize();
            int pcSlot = pcSize > 0 ? uniforms.size() : -1;
            return new VariantInputs(
                info.name(),
                rawVertHlsl,
                rawFragHlsl,
                List.copyOf(semanticNames),
                new java.util.ArrayList<>(info.colorTargetStates()),
                info.depthStencilState(),
                info.primitiveTopology(),
                info.cull(),
                info.polygonMode(),
                List.copyOf(info.vertexBuffers()),
                List.copyOf(info.attribBindings()),
                uniforms,
                pcSize,
                pcSlot
            );
        }

        long compileVariant(boolean flipY, boolean deferredSky) {
            String vs = this.rawVertHlsl;
            String ps = this.rawFragHlsl;
            if (this.name.contains("animate_sprite") || flipY) {
                vs = Dx12ShaderCompiler.injectVertexYFlip(vs);
            }
            if (deferredSky) {
                vs = SkyFarPlane.patchVertexShader(vs, SkyFarPlane.isZeroToOneDepth());
            }
            ps = Dx12ShaderCompiler.alignPsInputsWithVsOutputs(vs, ps);
            ps = Dx12ShaderCompiler.fixFxcSwitchDiscard(ps);
            String[] diag = ShaderCompilerDiag.applyDiagnostics(this.name, flipY, vs, ps);
            vs = diag[0];
            ps = diag[1];
            ByteBuffer desc = DevicePipelineDescBuilder.buildNativeDesc(this, vs, ps, flipY, deferredSky);
            return Dx12Native.dx12CreateGraphicsPipeline(desc);
        }
    }

    public Dx12CompiledRenderPipeline(BackendRenderPipeline.CreateInfo info, long defaultHandle,
        @Nullable VariantInputs variantInputs, boolean forceDepthStencilState) {
        this.name = info.name();
        this.defaultHandle = defaultHandle;
        this.variantInputs = variantInputs;
        this.hasDepthStencilState = forceDepthStencilState || info.depthStencilState() != null;

        int strideLen = 16;
        for (BackendRenderPipeline.CreateInfo.VertexBuffer vb : info.vertexBuffers()) {
            if (vb.bufferSlot() + 1 > strideLen) {
                strideLen = vb.bufferSlot() + 1;
            }
        }
        int[] strides = new int[strideLen];
        for (BackendRenderPipeline.CreateInfo.VertexBuffer vb : info.vertexBuffers()) {
            strides[vb.bufferSlot()] = vb.stride();
        }
        this.vertexStrides = strides;

        List<BindGroupLayout.UniformDescription> uniforms = info.uniforms();
        int uCount = uniforms.size();
        this.pushConstantsSize = info.pushConstantsSize();
        this.pushConstantSlot = this.pushConstantsSize > 0 ? uCount : -1;
        int totalCount = uCount + (this.pushConstantSlot >= 0 ? 1 : 0);
        int[] types = new int[totalCount];
        String[] names = new String[totalCount];
        int[] texelOrds = new int[totalCount];
        boolean anyTexel = false;
        for (int i = 0; i < uCount; i++) {
            BindGroupLayout.UniformDescription u = uniforms.get(i);
            names[i] = u.name();
            UniformType ut = u.type();
            if (ut == UniformType.UNIFORM_BUFFER) {
                types[i] = 0;
            } else if (ut == UniformType.COMBINED_IMAGE_SAMPLER) {
                types[i] = 1;
            } else {
                types[i] = 2;
                texelOrds[i] = u.gpuFormat().ordinal();
                anyTexel = true;
            }
        }
        if (this.pushConstantSlot >= 0) {
            types[this.pushConstantSlot] = 0;
            names[this.pushConstantSlot] = "$push_constants";
        }
        this.bindingTypes = types;
        this.bindingNames = names;
        this.texelFormatOrdinals = texelOrds;
        this.hasTexelBuffer = anyTexel;
    }

    public String name() {
        return this.name;
    }

    public long handle() {
        return this.defaultHandle;
    }

    /** Seeds precompiled variant handles created on a background loader thread. */
    void seedVariants(long flipYHandle, long deferredSkyHandle) {
        if (flipYHandle != 0L) {
            this.flipYHandle = flipYHandle;
        }
        if (deferredSkyHandle != 0L) {
            this.deferredSkyHandle = deferredSkyHandle;
        }
    }

    /** Returns (or lazily compiles) the native PSO handle for the requested pass mode. */
    long getOrCompileVariant(boolean flipY, boolean deferredSky) {
        if (this.closed) {
            return 0L;
        }
        if (flipY) {
            long h = this.flipYHandle;
            if (h == 0L && this.variantInputs != null) {
                synchronized (this) {
                    if (!this.closed && (h = this.flipYHandle) == 0L) {
                        h = this.variantInputs.compileVariant(true, false);
                        this.flipYHandle = h;
                    }
                }
            }
            return h != 0L ? h : this.defaultHandle;
        }
        if (deferredSky) {
            long h = this.deferredSkyHandle;
            if (h == 0L && this.variantInputs != null) {
                synchronized (this) {
                    if (!this.closed && (h = this.deferredSkyHandle) == 0L) {
                        h = this.variantInputs.compileVariant(false, true);
                        this.deferredSkyHandle = h;
                    }
                }
            }
            return h != 0L ? h : this.defaultHandle;
        }
        return this.defaultHandle;
    }

    boolean hasDepthStencilState() {
        return this.hasDepthStencilState;
    }

    int vertexStride(int slot) {
        return slot >= 0 && slot < this.vertexStrides.length ? this.vertexStrides[slot] : 0;
    }

    int[] bindingTypes() {
        return this.bindingTypes;
    }

    String[] bindingNames() {
        return this.bindingNames;
    }

    int[] texelFormatOrdinals() {
        return this.texelFormatOrdinals;
    }

    boolean hasTexelBuffer() {
        return this.hasTexelBuffer;
    }

    int pushConstantsSize() {
        return this.pushConstantsSize;
    }

    int pushConstantSlot() {
        return this.pushConstantSlot;
    }

    public boolean isValid() {
        return !this.closed && this.defaultHandle != 0L;
    }

    @Override
    public boolean isClosed() {
        return this.closed || this.defaultHandle == 0L;
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        if (this.defaultHandle != 0L) {
            Dx12Native.dx12DestroyPipeline(this.defaultHandle);
        }
        if (this.flipYHandle != 0L) {
            Dx12Native.dx12DestroyPipeline(this.flipYHandle);
            this.flipYHandle = 0L;
        }
        if (this.deferredSkyHandle != 0L) {
            Dx12Native.dx12DestroyPipeline(this.deferredSkyHandle);
            this.deferredSkyHandle = 0L;
        }
    }
}
