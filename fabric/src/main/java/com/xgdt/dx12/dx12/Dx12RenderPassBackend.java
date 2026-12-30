package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPass.RenderArea;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.Collection;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * D3D12 render pass backend (MC 26.3 RenderPearl {@link RenderPassBackend}).
 */
@Environment(EnvType.CLIENT)
public class Dx12RenderPassBackend implements RenderPassBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");
    private static final int USAGE_VERTEX = 0x20;
    private static final int USAGE_INDEX = 0x40;

    private final @Nullable Dx12Device device;
    private final @Nullable Dx12CommandEncoderBackend encoder;
    private final long ctx;
    private @Nullable RenderArea renderArea;
    private int outputWidth, outputHeight;
    private boolean hasDepth;
    private long colorTargetHandle;
    private boolean flipY;
    private int pushedDebugGroups = 0;

    private @Nullable Dx12CompiledRenderPipeline pipeline;
    private long activePsoHandle = 0L;
    private final RenderPassBindings bindings = new RenderPassBindings();
    private final RenderPassIndexBindings indexBindings = new RenderPassIndexBindings();
    private final RenderPassBatchScratch scratch = new RenderPassBatchScratch();
    private final RenderPassParallelBatch parallelBatch = new RenderPassParallelBatch();
    private final RenderPassPendingVbs pendingVbs = new RenderPassPendingVbs();
    private final RenderPass.UniformUploader uniformSetter = new RenderPass.UniformUploader() {
        @Override public void setUniform(String name, GpuBufferSlice value) { bindings.setUniform(name, value); }
        @Override public void pushConstants(ByteBuffer data) { Dx12RenderPassBackend.this.pushConstants(data); }
    };

    private long lastPipelineHandle = 0L;
    private boolean lastUseDepth = false;
    private final long[] lastVbHandles = new long[16];
    private final long[] lastVbOffsets = new long[16];
    private final int[] lastVbStrides = new int[16];
    private long lastIbHandle = 0L;
    private int lastIbType = -1;
    private boolean usingIndexBindings = false;
    private boolean hasScissor = false;
    private int lastScissorX = 0, lastScissorY = 0, lastScissorW = 0, lastScissorH = 0;

    public static long gProfMultiBatches = 0, gProfMultiDraws = 0, gProfMultiPathNs = 0;
    public static long gProfDrawIndexedCalls = 0, gProfDrawIndexedNs = 0;
    public static long gProfBuildNs = 0, gProfPrepareNs = 0, gProfWorkersNs = 0, gProfExecuteNs = 0;
    public static long gProfFallbacks = 0, gProfSharedBatchDraws = 0;
    public static long gProfSameVbBuf = 0, gProfSameVbOff = 0, gProfSameIbBuf = 0, gProfSameIdxType = 0;
    public static long gProfBatches = 0, gProfSharedDescBatches = 0, gProfSingleBundles = 0;
    public static long gProfSlotsTotal = 0, gProfBcTotal = 0;
    public static long gProfCbvVary = 0, gProfCbvSame = 0, gProfSrvVary = 0, gProfSrvSame = 0;
    public static long gProfVbSlotSame = 0, gProfSrvVaryFallbacks = 0;

    public static final class ChunkSectionDrawUploader
        implements BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader> {
        public final int sectionIdx;
        public ChunkSectionDrawUploader(int sectionIdx) { this.sectionIdx = sectionIdx; }
        @Override
        public void accept(GpuBufferSlice[] slices, RenderPass.UniformUploader uploader) {
            uploader.setUniform("ChunkSection", slices[this.sectionIdx]);
        }
    }

    public Dx12RenderPassBackend(@Nullable Dx12Device device, long ctx, @Nullable RenderArea renderArea,
        int outputWidth, int outputHeight, boolean hasDepth, long colorTargetHandle, boolean flipY) {
        this(device, null, ctx, renderArea, outputWidth, outputHeight, hasDepth, colorTargetHandle, flipY);
    }

    public Dx12RenderPassBackend(@Nullable Dx12Device device, @Nullable Dx12CommandEncoderBackend encoder,
        long ctx, @Nullable RenderArea renderArea, int outputWidth, int outputHeight,
        boolean hasDepth, long colorTargetHandle, boolean flipY) {
        this.device = device; this.encoder = encoder; this.ctx = ctx; this.renderArea = renderArea;
        this.outputWidth = outputWidth; this.outputHeight = outputHeight;
        this.hasDepth = hasDepth; this.colorTargetHandle = colorTargetHandle; this.flipY = flipY;
        Arrays.fill(this.lastVbOffsets, -1L);
    }

    long ctx() { return this.ctx; }
    boolean hasDepth() { return this.hasDepth; }
    int lastIbType() { return this.encoder != null ? this.encoder.lastIbType : this.lastIbType; }
    @Nullable Dx12CompiledRenderPipeline pipeline() { return this.pipeline; }
    void invalidateEncoderDescriptors() { if (this.encoder != null) this.encoder.invalidateDescriptorCache(); }

    private void clearLocalCache() {
        this.lastPipelineHandle = 0L; this.lastUseDepth = false;
        Arrays.fill(this.lastVbHandles, 0L); Arrays.fill(this.lastVbOffsets, -1L); Arrays.fill(this.lastVbStrides, 0);
        this.lastIbHandle = 0L; this.lastIbType = -1;
    }

    void invalidateCachedState() {
        if (this.encoder != null) this.encoder.invalidatePipelineCache(); else clearLocalCache();
        this.hasScissor = false; this.bindings.anyDescriptorDirty = true; this.indexBindings.markDirty();
    }

    void reset(@Nullable RenderArea renderArea, int outputWidth, int outputHeight,
        boolean hasDepth, long colorTargetHandle, boolean flipY) {
        this.renderArea = renderArea; this.outputWidth = outputWidth; this.outputHeight = outputHeight;
        this.hasDepth = hasDepth; this.colorTargetHandle = colorTargetHandle; this.flipY = flipY;
        this.pushedDebugGroups = 0; this.pipeline = null; this.activePsoHandle = 0L;
        this.bindings.reset(); this.indexBindings.reset(); this.pendingVbs.clear();
        this.usingIndexBindings = false; this.hasScissor = false;
        if (this.encoder == null) clearLocalCache();
    }

    void clearPassRefs() {
        this.pipeline = null; this.activePsoHandle = 0L;
        this.bindings.clearRefs(); this.indexBindings.clearRefs(); this.pendingVbs.clear();
        this.usingIndexBindings = false;
    }

    @Nullable public String pipelineLocation() { return this.pipeline == null ? null : this.pipeline.name(); }
    public long colorTargetHandle() { return this.colorTargetHandle; }
    public int outputWidth() { return this.outputWidth; }
    public int outputHeight() { return this.outputHeight; }
    public int areaX() { return this.renderArea != null ? this.renderArea.x() : 0; }
    public int areaY() { return this.renderArea != null ? this.renderArea.y() : 0; }
    public int areaWidth() { return this.renderArea != null ? this.renderArea.width() : this.outputWidth; }
    public int areaHeight() { return this.renderArea != null ? this.renderArea.height() : this.outputHeight; }

    @Override public void pushDebugGroup(Supplier<String> label) { this.pushedDebugGroups++; }
    @Override public void popDebugGroup() { this.pushedDebugGroups--; }
    @Override public void writeTimestamp(GpuQueryPool pool, int index) {
        Dx12Native.dx12WriteTimestamp(this.ctx, ((Dx12GpuQueryPool) pool).nativeHandle(), index);
    }

    @Override
    public void setPipeline(BackendRenderPipeline pipeline) {
        Dx12CompiledRenderPipeline compiled = (Dx12CompiledRenderPipeline) pipeline;
        if (compiled == null || compiled.isClosed()) {
            throw new IllegalStateException("Pipeline is closed or invalid");
        }
        boolean deferredSky = !this.flipY && SkyFarPlane.isSkyPassActive()
            && SkyFarPlane.isSkyPipelineLocation(compiled.name());
        long handle = compiled.getOrCompileVariant(this.flipY, deferredSky);
        if (IrisGbufferRuntime.isActive() && !this.flipY && this.hasDepth) {
            long override = IrisGbufferRuntime.resolveOverridePipeline(compiled, this.ctx, null);
            if (override != 0L) handle = override;
        }
        if (handle == 0L) throw new IllegalStateException("Pipeline " + compiled.name() + " variant handle is 0");
        Dx12CompiledRenderPipeline previous = this.pipeline;
        this.pipeline = compiled;
        this.activePsoHandle = handle;
        boolean useDepth = this.hasDepth && compiled.hasDepthStencilState();
        boolean samePso = this.encoder != null
            ? (handle == this.encoder.lastPipelineHandle && useDepth == this.encoder.lastUseDepth)
            : (handle == this.lastPipelineHandle && useDepth == this.lastUseDepth);
        if (samePso) {
            if (previous != compiled) { this.bindings.anyDescriptorDirty = true; this.indexBindings.markDirty(); }
            this.pendingVbs.flush(this);
            return;
        }
        this.bindings.anyDescriptorDirty = true;
        this.indexBindings.markDirty();
        if (!Dx12Native.dx12SetPipeline(this.ctx, handle, useDepth)) {
            throw new IllegalStateException("dx12SetPipeline failed for " + compiled.name());
        }
        if (this.encoder != null) {
            this.encoder.lastPipelineHandle = handle; this.encoder.lastUseDepth = useDepth;
            this.encoder.invalidateDescriptorCache();
        } else {
            this.lastPipelineHandle = handle; this.lastUseDepth = useDepth;
        }
        this.pendingVbs.flush(this);
    }

    @Override public void setUniform(int index, @Nullable Object value) {
        this.usingIndexBindings = true;
        this.bindings.anyDescriptorDirty = false;
        this.indexBindings.setUniform(index, value);
    }
    @Override public void pushConstants(ByteBuffer data) {
        this.usingIndexBindings = true;
        this.bindings.anyDescriptorDirty = false;
        this.indexBindings.pushConstants(data, this.encoder, this.pipeline);
    }

    public void bindTexture(String name, @Nullable GpuTextureView v, @Nullable GpuSampler s) {
        this.usingIndexBindings = false;
        this.bindings.bindTexture(name, v, s);
    }
    public void setUniform(String name, GpuBuffer value) { this.usingIndexBindings = false; this.bindings.setUniform(name, value); }
    public void setUniform(String name, GpuBufferSlice value) { this.usingIndexBindings = false; this.bindings.setUniform(name, value); }
    void pushDescriptors() {
        if (IrisGbufferRuntime.hasActiveOverride() && IrisGbufferRuntime.pushOverrideDescriptorsIfActive(
            this.ctx, this.encoder, this.pipeline, this.activePsoHandle,
            this.bindings, this.usingIndexBindings, this.indexBindings)) return;
        if (this.usingIndexBindings || this.indexBindings.isDirty()) {
            this.indexBindings.pushDescriptors(this.ctx, this.encoder, this.pipeline, this.activePsoHandle);
        } else {
            this.bindings.pushDescriptors(this.ctx, this.encoder, this.pipeline, this.activePsoHandle);
        }
    }

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        int scissorY = this.flipY ? y : this.outputHeight - y - height;
        if (this.hasScissor && this.lastScissorX == x && this.lastScissorY == scissorY
            && this.lastScissorW == width && this.lastScissorH == height) return;
        if (!Dx12Native.dx12SetScissor(this.ctx, x, scissorY, width, height)) {
            LOGGER.error("dx12SetScissor failed ({} {} {} {})", x, scissorY, width, height);
            return;
        }
        this.hasScissor = true;
        this.lastScissorX = x; this.lastScissorY = scissorY;
        this.lastScissorW = width; this.lastScissorH = height;
    }

    @Override
    public void disableScissor() {
        RenderArea area = this.renderArea;
        if (area != null) this.enableScissor(area.x(), area.y(), area.width(), area.height());
        else this.enableScissor(0, 0, this.outputWidth, this.outputHeight);
    }

    @Override
    public void setVertexBuffer(int slot, @Nullable GpuBufferSlice vertexBuffer) {
        if (vertexBuffer != null) this.setVertexBufferRaw(slot, vertexBuffer.buffer(), vertexBuffer.offset());
    }

    void setVertexBufferRaw(int slot, GpuBuffer buffer, long vbOffset) {
        if (buffer.isClosed()) throw new IllegalStateException("Vertex buffer at slot " + slot + " has been closed!");
        if ((buffer.usage() & USAGE_VERTEX) == 0) {
            throw new IllegalStateException("Vertex buffer at slot " + slot + " doesn't have USAGE_VERTEX!");
        }
        int stride = this.pipeline != null ? this.pipeline.vertexStride(slot) : 0;
        if (stride == 0) { this.pendingVbs.defer(slot, buffer, vbOffset); return; }
        this.pendingVbs.clearSlot(slot);
        long handle = ((Dx12GpuBuffer) buffer).handle();
        final long[] vbH = this.encoder != null ? this.encoder.lastVbHandles : this.lastVbHandles;
        final long[] vbO = this.encoder != null ? this.encoder.lastVbOffsets : this.lastVbOffsets;
        final int[] vbS = this.encoder != null ? this.encoder.lastVbStrides : this.lastVbStrides;
        if (slot >= 0 && slot < vbH.length && vbH[slot] == handle && vbO[slot] == vbOffset && vbS[slot] == stride) return;
        if (!Dx12Native.dx12SetVertexBuffer(this.ctx, slot, handle, vbOffset, stride)) {
            throw new IllegalStateException("dx12SetVertexBuffer failed");
        }
        if (slot >= 0 && slot < vbH.length) {
            vbH[slot] = handle; vbO[slot] = vbOffset; vbS[slot] = stride;
            if (this.encoder != null && slot > this.encoder.maxBoundVbSlot) this.encoder.maxBoundVbSlot = slot;
        }
    }

    @Override
    public void setIndexBuffer(GpuBuffer indexBuffer, IndexType indexType) {
        if (indexBuffer.isClosed()) throw new IllegalStateException("Index buffer has been closed!");
        if ((indexBuffer.usage() & USAGE_INDEX) == 0) {
            throw new IllegalStateException("Index buffer doesn't have USAGE_INDEX!");
        }
        long handle = ((Dx12GpuBuffer) indexBuffer).handle();
        int type = indexType == IndexType.INT ? 1 : 0;
        boolean same = this.encoder != null
            ? (this.encoder.lastIbHandle == handle && this.encoder.lastIbType == type)
            : (this.lastIbHandle == handle && this.lastIbType == type);
        if (same) return;
        if (!Dx12Native.dx12SetIndexBuffer(this.ctx, handle, type)) {
            throw new IllegalStateException("dx12SetIndexBuffer failed");
        }
        if (this.encoder != null) { this.encoder.lastIbHandle = handle; this.encoder.lastIbType = type; }
        else { this.lastIbHandle = handle; this.lastIbType = type; }
    }

    @Override
    public void drawIndexed(int indexCount, int instanceCount, int firstIndex, int vertexOffset, int firstInstance) {
        final long profT0 = Dx12Native.PROF ? System.nanoTime() : 0L;
        this.pushDescriptors();
        if (!Dx12Native.dx12DrawIndexed(this.ctx, indexCount, instanceCount, firstIndex, vertexOffset, firstInstance)) {
            throw new IllegalStateException("dx12DrawIndexed failed");
        }
        if (profT0 != 0L) { gProfDrawIndexedCalls++; gProfDrawIndexedNs += System.nanoTime() - profT0; }
    }

    @Override
    public void multiDrawIndexed(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
        RenderPassDrawOps.multiDrawIndexed(this, this.scratch, drawParameters, instanceCount, firstInstance, drawCount);
    }

    @Override
    public void multiDrawIndexed(PointerBuffer a, IntBuffer b, IntBuffer c, int drawCount) {
        RenderPassDrawOps.multiDrawIndexedSeparate(this, this.scratch, a, b, c, drawCount);
    }

    @Override
    public void drawIndexedIndirect(GpuBufferSlice commands, int drawCount) {
        this.pushDescriptors();
        if (!Dx12Native.dx12DrawIndexedIndirect(this.ctx, ((Dx12GpuBuffer) commands.buffer()).handle(), commands.offset(), drawCount)) {
            throw new IllegalStateException("dx12DrawIndexedIndirect failed");
        }
    }

    public <T> void drawMultipleIndexed(Collection<RenderPass.Draw<T>> draws,
        @Nullable GpuBuffer defaultIndexBuffer, @Nullable IndexType defaultIndexType,
        Collection<String> dynamicUniforms, T uniformArgument) {
        RenderPassDrawOps.drawMultipleIndexed(this, this.bindings, this.scratch, this.parallelBatch,
            this.uniformSetter, draws, defaultIndexBuffer, defaultIndexType, uniformArgument);
    }

    @Override
    public void draw(int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
        this.pushDescriptors();
        if (!Dx12Native.dx12Draw(this.ctx, vertexCount, instanceCount, firstVertex, firstInstance)) {
            throw new IllegalStateException("dx12Draw failed");
        }
    }

    @Override
    public void multiDraw(IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
        for (int i = 0; i < drawCount; i++) {
            this.draw(drawParameters.get(drawParameters.position() + 1), instanceCount, drawParameters.get(), firstInstance);
            drawParameters.get();
        }
    }

    @Override
    public void multiDraw(IntBuffer firstVertices, IntBuffer vertexCounts, int drawCount) {
        RenderPassDrawOps.multiDrawSeparate(this, firstVertices, vertexCounts, drawCount);
    }

    @Override
    public void drawIndirect(GpuBufferSlice commands, int drawCount) {
        this.pushDescriptors();
        if (!Dx12Native.dx12DrawIndirect(this.ctx, ((Dx12GpuBuffer) commands.buffer()).handle(), commands.offset(), drawCount)) {
            throw new IllegalStateException("dx12DrawIndirect failed");
        }
    }
}
