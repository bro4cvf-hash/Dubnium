package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * O(1) index-based uniform/texture/push-constant binding state for MC 26.3
 * {@code RenderPassBackend.setUniform(int, Object)} and {@code pushConstants(ByteBuffer)}.
 *
 * <p>Keeps {@link Dx12RenderPassBackend} and {@link RenderPassBindings} under the
 * 350-line file limit. Push constants use Option A (256-byte-aligned transient upload
 * slice bound as a CBV at {@code pipeline.pushConstantSlot()}).
 */
@Environment(EnvType.CLIENT)
final class RenderPassIndexBindings {
    private static final int INITIAL_SLOTS = 16;

    private static final class DescriptorScratch {
        final int[] types, texelFormats;
        final long[] buffers, offsets, lengths, views, viewTexHandles;

        DescriptorScratch(int count) {
            this.types = new int[count];
            this.texelFormats = new int[count];
            this.buffers = new long[count];
            this.offsets = new long[count];
            this.lengths = new long[count];
            this.views = new long[count];
            this.viewTexHandles = new long[count];
        }
    }

    private Object[] slots = new Object[INITIAL_SLOTS];
    private int maxSlot = -1;
    private @Nullable GpuBufferSlice pushConstantSlice;
    private boolean dirty;
    private final DescriptorScratch[] scratchPool = new DescriptorScratch[33];

    void reset() {
        this.clearRefs();
        this.dirty = false;
    }

    void clearRefs() {
        if (this.maxSlot >= 0) {
            Arrays.fill(this.slots, 0, this.maxSlot + 1, null);
            this.maxSlot = -1;
        }
        this.pushConstantSlice = null;
    }

    boolean isDirty() {
        return this.dirty;
    }

    void markDirty() {
        this.dirty = true;
    }

    void markClean() {
        this.dirty = false;
    }

    @Nullable GpuBufferSlice getUniformByName(@Nullable Dx12CompiledRenderPipeline pipeline, String name) {
        if (pipeline == null || name == null) return null;
        String[] names = pipeline.bindingNames();
        int[] types = pipeline.bindingTypes();
        int len = Math.min(names.length, Math.min(types.length, this.slots.length));
        for (int i = 0; i < len; i++) {
            if (types[i] != 1 && name.equals(names[i])) {
                Object val = this.slots[i];
                if (val instanceof GpuBufferSlice slice) return slice;
                if (val instanceof GpuBuffer buf) return buf.slice();
                return null;
            }
        }
        return null;
    }

    @Nullable Dx12GpuTextureView getTextureViewByName(@Nullable Dx12CompiledRenderPipeline pipeline, String name) {
        if (pipeline == null || name == null) return null;
        String[] names = pipeline.bindingNames();
        int[] types = pipeline.bindingTypes();
        int len = Math.min(names.length, Math.min(types.length, this.slots.length));
        for (int i = 0; i < len; i++) {
            if (types[i] == 1 && name.equals(names[i])) {
                return (this.slots[i] instanceof TextureViewAndSampler tvs
                    && tvs.view() instanceof Dx12GpuTextureView dxView) ? dxView : null;
            }
        }
        return null;
    }

    void setUniform(int index, @Nullable Object value) {
        if (index < 0) {
            return;
        }
        if (index >= this.slots.length) {
            int next = Math.max(index + 1, this.slots.length << 1);
            this.slots = Arrays.copyOf(this.slots, next);
        }
        if (this.slots[index] == value) {
            return;
        }
        this.slots[index] = value;
        if (index > this.maxSlot) {
            this.maxSlot = index;
        }
        this.dirty = true;
    }

    void pushConstants(ByteBuffer data, @Nullable Dx12CommandEncoderBackend encoder,
        @Nullable Dx12CompiledRenderPipeline pipeline) {
        if (encoder == null || pipeline == null || data == null || !data.hasRemaining()) {
            return;
        }
        int pcSlot = pipeline.pushConstantSlot();
        if (pcSlot < 0) {
            return;
        }
        int size = data.remaining();
        int alignedSize = (size + 255) & ~255;
        GpuBufferSlice.MappedView mapped = encoder.transientMemory().allocateGpuMapped(
            alignedSize, 256L, GpuBuffer.USAGE_UNIFORM);
        try {
            MemoryUtil.memCopy(data, mapped.data());
            this.pushConstantSlice = mapped.slice();
            this.dirty = true;
        } finally {
            mapped.close();
        }
    }

    void pushDescriptors(long ctx, @Nullable Dx12CommandEncoderBackend encoder,
        @Nullable Dx12CompiledRenderPipeline pipeline, long activePsoHandle) {
        if (!this.dirty || pipeline == null || !pipeline.isValid()) {
            return;
        }
        this.dirty = false;
        int[] bTypes = pipeline.bindingTypes();
        int count = bTypes.length;
        if (count == 0) {
            return;
        }
        // dx12PushDescriptors reads GetArrayLength(types), so scratch arrays must match count exactly.
        DescriptorScratch scratch = acquireScratch(count);
        int[] types = scratch.types;
        long[] buffers = scratch.buffers;
        long[] offsets = scratch.offsets;
        long[] lengths = scratch.lengths;
        int[] texelFormats = scratch.texelFormats;
        long[] views = scratch.views;
        long[] viewTexHandles = scratch.viewTexHandles;
        int[] bTexelOrds = pipeline.texelFormatOrdinals();
        int pcSlot = pipeline.pushConstantSlot();
        for (int i = 0; i < count; i++) {
            int type = bTypes[i];
            types[i] = type;
            if (i == pcSlot) {
                GpuBufferSlice pc = this.pushConstantSlice;
                if (pc == null || pc.buffer().isClosed()) {
                    throw new IllegalStateException("Push constants not uploaded before draw");
                }
                buffers[i] = ((Dx12GpuBuffer) pc.buffer()).handle();
                offsets[i] = pc.offset();
                lengths[i] = pc.length();
                texelFormats[i] = 0;
                views[i] = 0L;
                viewTexHandles[i] = 0L;
                continue;
            }
            Object val = i < this.slots.length ? this.slots[i] : null;
            if (type == 1) {
                if (!(val instanceof TextureViewAndSampler tvs)) {
                    throw new IllegalStateException("Texture slot " + i + " not bound before draw");
                }
                Dx12GpuTextureView view = (Dx12GpuTextureView) tvs.view();
                if (view.isClosed()) {
                    throw new IllegalStateException("Texture slot " + i + " is closed");
                }
                buffers[i] = 0L;
                offsets[i] = 0L;
                lengths[i] = 0L;
                texelFormats[i] = 0;
                views[i] = view.handle();
                GpuTexture tex = view.texture();
                viewTexHandles[i] = (tex instanceof Dx12GpuTexture dxTex) ? dxTex.handle() : 0L;
            } else {
                GpuBufferSlice slice = resolveSlice(val, i);
                if (slice.buffer().isClosed()) {
                    throw new IllegalStateException("Uniform slot " + i + " buffer is closed");
                }
                buffers[i] = ((Dx12GpuBuffer) slice.buffer()).handle();
                offsets[i] = slice.offset();
                lengths[i] = slice.length();
                texelFormats[i] = type == 2 ? bTexelOrds[i] : 0;
                views[i] = 0L;
                viewTexHandles[i] = 0L;
            }
        }
        if (encoder != null && encoder.matchesLastDescriptors(
            activePsoHandle, count, types, buffers, offsets,
            lengths, texelFormats, views)) {
            return;
        }
        if (!Dx12Native.dx12PushDescriptors(ctx, types, buffers,
            offsets, lengths, texelFormats, views)) {
            throw new IllegalStateException("dx12PushDescriptors failed");
        }
        if (encoder != null) {
            encoder.recordLastDescriptors(activePsoHandle, count, types, buffers,
                offsets, lengths, texelFormats, views, viewTexHandles);
        }
    }

    private static GpuBufferSlice resolveSlice(@Nullable Object val, int slot) {
        if (val instanceof GpuBufferSlice slice) {
            return slice;
        }
        if (val instanceof GpuBuffer buf) {
            return buf.slice();
        }
        throw new IllegalStateException("Uniform slot " + slot + " was not set before draw");
    }

    private DescriptorScratch acquireScratch(int count) {
        if (count < this.scratchPool.length) {
            DescriptorScratch s = this.scratchPool[count];
            if (s == null) {
                s = new DescriptorScratch(count);
                this.scratchPool[count] = s;
            }
            return s;
        }
        return new DescriptorScratch(count);
    }
}
