package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-pass uniform/texture binding table and descriptor push logic
 * extracted from {@link Dx12RenderPassBackend}.
 */
@Environment(EnvType.CLIENT)
final class RenderPassBindings {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    private static final class DescriptorScratch {
        final int[] types, texelFormats;
        final long[] buffers, offsets, lengths, views, viewTexHandles;

        DescriptorScratch(int count) {
            this.types = new int[count]; this.texelFormats = new int[count];
            this.buffers = new long[count]; this.offsets = new long[count];
            this.lengths = new long[count]; this.views = new long[count];
            this.viewTexHandles = new long[count];
        }
    }

    boolean anyDescriptorDirty = false;
    String[] uniformNames = new String[16];
    GpuBufferSlice[] uniformValues = new GpuBufferSlice[16];
    int uniformCount = 0;
    private @Nullable String lastUniformName = null;
    private int lastUniformSlot = -1;

    String[] texNames = new String[16];
    Dx12GpuTextureView[] texViews = new Dx12GpuTextureView[16];
    Dx12GpuSampler[] texSamplers = new Dx12GpuSampler[16];
    int texCount = 0;
    private @Nullable String lastTexName = null;
    private int lastTexSlot = -1;
    /** P22：帧计数，用于每帧打印一次 DynamicTransforms offset 诊断（确认 ring buffer rotate 生效）。 */
    private int frameCount = 0;
    private final DescriptorScratch[] descScratchPool = new DescriptorScratch[33];

    void reset() {
        this.anyDescriptorDirty = false;
        this.uniformCount = 0;
        this.lastUniformName = null;
        this.lastUniformSlot = -1;
        this.texCount = 0;
        this.lastTexName = null;
        this.lastTexSlot = -1;
        this.frameCount = 0;
    }

    void clearRefs() {
        this.lastUniformName = null;
        this.lastUniformSlot = -1;
        this.lastTexName = null;
        this.lastTexSlot = -1;
        int uc = this.uniformCount;
        if (uc > 0) {
            java.util.Arrays.fill(this.uniformValues, 0, uc, null);
            this.uniformCount = 0;
        }
        int tc = this.texCount;
        if (tc > 0) {
            java.util.Arrays.fill(this.texViews, 0, tc, null);
            java.util.Arrays.fill(this.texSamplers, 0, tc, null);
            this.texCount = 0;
        }
    }

    private DescriptorScratch acquireDescriptorScratch(int count) {
        if (count < this.descScratchPool.length) {
            DescriptorScratch s = this.descScratchPool[count];
            if (s == null) {
                s = new DescriptorScratch(count);
                this.descScratchPool[count] = s;
            }
            return s;
        }
        return new DescriptorScratch(count);
    }

    int findUniformSlot(String name) {
        if (name == this.lastUniformName && this.lastUniformSlot >= 0) {
            return this.lastUniformSlot;
        }
        final String[] names = this.uniformNames;
        final int count = this.uniformCount;
        for (int i = 0; i < count; i++) {
            if (names[i] == name) {
                this.lastUniformName = name;
                this.lastUniformSlot = i;
                return i;
            }
        }
        for (int i = 0; i < count; i++) {
            if (name.equals(names[i])) {
                this.lastUniformName = name;
                this.lastUniformSlot = i;
                return i;
            }
        }
        return -1;
    }

    @Nullable GpuBufferSlice getUniform(String name) {
        int slot = this.findUniformSlot(name);
        return slot >= 0 ? this.uniformValues[slot] : null;
    }

    void appendUniform(String name, GpuBufferSlice value) {
        int count = this.uniformCount;
        if (count == this.uniformNames.length) {
            int next = count << 1;
            this.uniformNames = java.util.Arrays.copyOf(this.uniformNames, next);
            this.uniformValues = java.util.Arrays.copyOf(this.uniformValues, next);
        }
        this.uniformNames[count] = name;
        this.uniformValues[count] = value;
        this.uniformCount = count + 1;
        this.lastUniformName = name;
        this.lastUniformSlot = count;
    }

    int findTexSlot(String name) {
        if (name == this.lastTexName && this.lastTexSlot >= 0) {
            return this.lastTexSlot;
        }
        final String[] names = this.texNames;
        final int count = this.texCount;
        for (int i = 0; i < count; i++) {
            if (names[i] == name) {
                this.lastTexName = name;
                this.lastTexSlot = i;
                return i;
            }
        }
        for (int i = 0; i < count; i++) {
            if (name.equals(names[i])) {
                this.lastTexName = name;
                this.lastTexSlot = i;
                return i;
            }
        }
        return -1;
    }

    @Nullable Dx12GpuTextureView getTextureView(String name) {
        int slot = this.findTexSlot(name);
        return slot >= 0 ? this.texViews[slot] : null;
    }

    private void appendTexture(String name, Dx12GpuTextureView view, Dx12GpuSampler sampler) {
        int count = this.texCount;
        if (count == this.texNames.length) {
            int next = count << 1;
            this.texNames = java.util.Arrays.copyOf(this.texNames, next);
            this.texViews = java.util.Arrays.copyOf(this.texViews, next);
            this.texSamplers = java.util.Arrays.copyOf(this.texSamplers, next);
        }
        this.texNames[count] = name;
        this.texViews[count] = view;
        this.texSamplers[count] = sampler;
        this.texCount = count + 1;
        this.lastTexName = name;
        this.lastTexSlot = count;
    }

    void bindTexture(String name, @Nullable GpuTextureView textureView, @Nullable GpuSampler sampler) {
        if (textureView == null || sampler == null) {
            if (textureView != null || sampler != null) {
                throw new IllegalArgumentException("Both texture and sampler must be null or non-null");
            }
            int slot = this.findTexSlot(name);
            if (slot >= 0) {
                this.texViews[slot] = null;
                this.texSamplers[slot] = null;
            }
            return;
        }
        int slot = this.findTexSlot(name);
        if (slot >= 0) {
            if (this.texViews[slot] == textureView && this.texSamplers[slot] == sampler) {
                return;
            }
            this.texViews[slot] = (Dx12GpuTextureView) textureView;
            this.texSamplers[slot] = (Dx12GpuSampler) sampler;
        } else {
            this.appendTexture(name, (Dx12GpuTextureView) textureView, (Dx12GpuSampler) sampler);
        }
        this.anyDescriptorDirty = true;
    }

    void setUniform(String name, GpuBuffer value) {
        int slot = this.findUniformSlot(name);
        if (slot >= 0) {
            GpuBufferSlice existing = this.uniformValues[slot];
            if (existing != null && existing.buffer() == value
                && existing.offset() == 0L && existing.length() == value.size()) {
                return;
            }
            this.uniformValues[slot] = value.slice();
            this.anyDescriptorDirty = true;
            return;
        }
        this.appendUniform(name, value.slice());
        this.anyDescriptorDirty = true;
    }

    void setUniform(String name, GpuBufferSlice value) {
        if (Dx12Native.LOG_VERBOSE && value != null && value.length() >= 4) {
            checkUniformNanVerbose(name, value);
        }
        int slot = this.findUniformSlot(name);
        if (slot >= 0) {
            GpuBufferSlice existing = this.uniformValues[slot];
            if (existing != null && existing.buffer() == value.buffer()
                && existing.offset() == value.offset() && existing.length() == value.length()) {
                return;
            }
            this.uniformValues[slot] = value;
            this.anyDescriptorDirty = true;
            return;
        }
        this.appendUniform(name, value);
        this.anyDescriptorDirty = true;
    }

    private static void checkUniformNanVerbose(String name, GpuBufferSlice value) {
        try (GpuBufferSlice.MappedView mv = value.buffer().map(value.offset(),
                Math.min(value.length(), 64L), true, false)) {
            java.nio.FloatBuffer fb = mv.data().order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            int limit = (int) Math.min(fb.remaining(), 16);
            for (int i = 0; i < limit; i++) {
                if (fb.hasRemaining()) {
                    float fv = fb.get();
                    if (Float.isNaN(fv) || Float.isInfinite(fv)) {
                        long bufId = (value.buffer() instanceof Dx12GpuBuffer b) ? b.handle() : 0L;
                        System.err.printf("[dx12-java] NaN uniform '%s' buf=%x idx=%d val=%s%n",
                            name, bufId, i, Float.isNaN(fv) ? "NaN" : "Inf");
                        System.err.flush();
                    }
                }
            }
        } catch (Exception ignored) {
            // map 失败（如 READONLY buffer）时忽略
        }
    }

    void pushDescriptors(long ctx, @Nullable Dx12CommandEncoderBackend encoder,
        @Nullable Dx12CompiledRenderPipeline pipeline, long activePsoHandle) {
        if (!this.anyDescriptorDirty) {
            return;
        }
        this.anyDescriptorDirty = false;
        this.frameCount++;
        if (pipeline == null || !pipeline.isValid()) {
            LOGGER.warn("pushDescriptors: SKIP (pipeline null or invalid)");
            return;
        }
        int[] bTypes = pipeline.bindingTypes();
        int count = bTypes.length;
        if (count == 0) {
            LOGGER.warn("pushDescriptors: SKIP (0 bindings)");
            return;
        }
        String[] bNames = pipeline.bindingNames();
        int[] bTexelOrds = pipeline.texelFormatOrdinals();
        DescriptorScratch scratch = acquireDescriptorScratch(count);
        int[] types = scratch.types;
        long[] buffers = scratch.buffers;
        long[] offsets = scratch.offsets;
        long[] lengths = scratch.lengths;
        int[] texelFormats = scratch.texelFormats;
        long[] views = scratch.views;
        long[] viewTexHandles = scratch.viewTexHandles;
        for (int i = 0; i < count; i++) {
            int type = bTypes[i];
            String name = bNames[i];
            types[i] = type;
            if (type == 0) {
                GpuBufferSlice value = requireUniform(name);
                buffers[i] = ((Dx12GpuBuffer) value.buffer()).handle();
                offsets[i] = value.offset();
                lengths[i] = value.length();
                texelFormats[i] = 0;
                views[i] = 0L;
                viewTexHandles[i] = 0L;
            } else if (type == 1) {
                Dx12GpuTextureView view = this.getTextureView(name);
                if (view == null) {
                    throw new IllegalStateException("Texture '" + name + "' was not bound before draw");
                }
                if (view.isClosed()) {
                    throw new IllegalStateException("Texture '" + name + "' is closed");
                }
                buffers[i] = 0L;
                offsets[i] = 0L;
                lengths[i] = 0L;
                texelFormats[i] = 0;
                views[i] = view.handle();
                GpuTexture tex = view.texture();
                viewTexHandles[i] = (tex instanceof Dx12GpuTexture dxTex) ? dxTex.handle() : 0L;
            } else {
                GpuBufferSlice value = requireUniform(name);
                buffers[i] = ((Dx12GpuBuffer) value.buffer()).handle();
                offsets[i] = value.offset();
                lengths[i] = value.length();
                texelFormats[i] = bTexelOrds[i];
                views[i] = 0L;
                viewTexHandles[i] = 0L;
            }
        }
        long pipelineHandle = activePsoHandle != 0L ? activePsoHandle : pipeline.handle();
        if (encoder != null && encoder.matchesLastDescriptors(
                pipelineHandle, count, types, buffers, offsets, lengths, texelFormats, views)) {
            return;
        }
        if (!Dx12Native.dx12PushDescriptors(ctx, types, buffers, offsets, lengths, texelFormats, views)) {
            throw new IllegalStateException("dx12PushDescriptors failed");
        }
        if (encoder != null) {
            encoder.recordLastDescriptors(
                pipelineHandle, count, types, buffers, offsets, lengths, texelFormats, views, viewTexHandles);
        }
    }

    private GpuBufferSlice requireUniform(String name) {
        GpuBufferSlice value = this.getUniform(name);
        if (value == null) {
            throw new IllegalStateException("Uniform '" + name + "' was not set before draw");
        }
        if (value.buffer().isClosed()) {
            throw new IllegalStateException("Uniform '" + name + "' buffer is closed");
        }
        return value;
    }
}
