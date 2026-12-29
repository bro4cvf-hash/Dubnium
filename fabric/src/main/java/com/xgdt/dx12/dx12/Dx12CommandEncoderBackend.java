package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.nio.ByteBuffer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

/**
 * D3D12 {@link CommandEncoderBackend}, mirroring the official
 * {@code VulkanCommandEncoder}.
 */
@Environment(EnvType.CLIENT)
public class Dx12CommandEncoderBackend implements CommandEncoderBackend {
    final long ctx;
    private final @Nullable Dx12Device device;
    private final Dx12TransientMemory transientMemory;
    private final CommandEncoderCallbacks callbacks;
    private final CommandEncoderStateCache stateCache;
    private final CommandEncoderFencePool fencePool;
    private final CommandEncoderPassFactory passFactory;
    private @Nullable Dx12RenderPassBackend currentRenderPass;
    // Reusable active render pass instance (single-threaded, non-reentrant; skipped in LOG_VERBOSE for P27 dumps).
    private @Nullable Dx12RenderPassBackend reusableRenderPass;
    private boolean reusablePassInUse = false;
    /** P42：标记当前 submit() 走的是 ASYNC 路径。 */
    boolean inAsyncSubmit = false;
    /** P61（多帧飞行-延迟结算）：本帧提交已交给渲染线程、但尚未结算完成。 */
    boolean pendingSubmit = false;
    // W11-B: snapshot of queueFenceValue immediately before handing the frame to renderThreadFunc.
    long preSubmitQueueFence = 0L;
    boolean listOpen = false;
    boolean needsNativeListCheck = false;
    // Cross-pass PSO + IA cache: D3D12 preserves bound PSO/root sig/VB/IB across OMSetRenderTargets.
    long lastPipelineHandle = 0L;
    boolean lastUseDepth = false;
    final long[] lastVbHandles = new long[16];
    final long[] lastVbOffsets = new long[16];
    final int[] lastVbStrides = new int[16];
    int maxBoundVbSlot = -1;
    long lastIbHandle = 0L;
    int lastIbType = -1;

    public Dx12CommandEncoderBackend() {
        this(null);
    }

    public Dx12CommandEncoderBackend(@Nullable Dx12Device device) {
        this.device = device;
        this.ctx = Dx12Native.dx12CreateCommandEncoder();
        if (this.ctx == 0) {
            throw new IllegalStateException("dx12CreateCommandEncoder returned a null handle");
        }
        this.callbacks = new CommandEncoderCallbacks(this.ctx);
        this.stateCache = new CommandEncoderStateCache(this);
        this.fencePool = new CommandEncoderFencePool(this);
        this.passFactory = new CommandEncoderPassFactory(this);
        this.transientMemory = new Dx12TransientMemory(this.ctx, this::ensureListOpen);
        // P33 fix：在构造函数中打开命令列表。beginCommandList 现在是幂等的
        // （C++ 侧若 listOpen=1 则跳过 Reset），因此 submit() 可安全再次调用而
        // 不会触发 allocator Reset E_FAIL。
        Dx12Native.dx12BeginCommandList(this.ctx);
        this.listOpen = true;
    }

    /** Native CommandContext* handle (used by surface blit + render pass). */
    long nativeHandle() {
        return this.ctx;
    }

    public long dx12NativeHandle() {
        return this.ctx;
    }

    public void dx12EnsureListOpen() {
        this.ensureListOpen();
    }

    public void dx12InvalidatePipelineCache() {
        this.invalidatePipelineCache();
    }

    /** Invalidates only PSO + descriptor caches (for compute dispatches that leave IA VB/IB intact). */
    public void dx12InvalidatePsoAndDescriptorCache() {
        this.lastPipelineHandle = 0L;
        this.lastUseDepth = false;
        this.stateCache.invalidateDescriptors();
    }

    public boolean dx12HasActiveRenderPass() {
        return this.currentRenderPass != null;
    }
    public void dx12InvalidateActivePassState() {
        if (this.currentRenderPass != null) this.currentRenderPass.invalidateCachedState(); else this.invalidatePipelineCache();
    }

    /** Invalidates cross-pass PSO and IA (VB/IB) caches (called after list reset/submit/end/ExecuteBundle). */
    void invalidatePipelineCache() {
        this.lastPipelineHandle = 0L;
        this.lastUseDepth = false;
        if (this.maxBoundVbSlot >= 0) {
            int end = this.maxBoundVbSlot + 1;
            java.util.Arrays.fill(this.lastVbHandles, 0, end, 0L);
            java.util.Arrays.fill(this.lastVbOffsets, 0, end, -1L);
            java.util.Arrays.fill(this.lastVbStrides, 0, end, 0);
            this.maxBoundVbSlot = -1;
        }
        this.lastIbHandle = 0L;
        this.lastIbType = -1;
        this.stateCache.invalidateDescriptors();
    }

    void invalidateDescriptorCache() {
        this.stateCache.invalidateDescriptors();
    }

    boolean matchesLastDescriptors(long pipelineHandle, int count, int[] types, long[] buffers,
        long[] offsets, long[] lengths, int[] texelFormats, long[] views) {
        return this.stateCache.matchesLastDescriptors(
            pipelineHandle, count, types, buffers, offsets, lengths, texelFormats, views);
    }

    void recordLastDescriptors(long pipelineHandle, int count, int[] types, long[] buffers,
        long[] offsets, long[] lengths, int[] texelFormats, long[] views, long[] viewTexHandles) {
        this.stateCache.recordLastDescriptors(
            pipelineHandle, count, types, buffers, offsets, lengths, texelFormats, views, viewTexHandles);
    }

    boolean hasAnyPendingClears() {
        return this.stateCache.hasAnyPendingClears();
    }

    void consumePendingClearsForStickyPass(long color, long depth, byte[] outColorClearFlag,
        float[] outColorClearRgba, byte[] outDepthClearFlag, double[] outDepthClearValue) {
        this.stateCache.consumePendingClearsForStickyPass(
            color, depth, outColorClearFlag, outColorClearRgba, outDepthClearFlag, outDepthClearValue);
    }

    private void ensureListOpen() {
        settlePendingSubmit();
        this.verifyAndReopenListIfNeeded();
    }

    boolean ensureListOpenReopened() {
        settlePendingSubmit();
        return this.verifyAndReopenListIfNeeded();
    }

    boolean verifyAndReopenListIfNeeded() {
        if (this.listOpen && !this.needsNativeListCheck) {
            return false;
        }
        boolean nativeOpen = Dx12Native.dx12IsListOpen(this.ctx);
        this.needsNativeListCheck = false;
        if (nativeOpen) {
            this.listOpen = true;
            return false;
        }
        this.listOpen = false;
        Dx12StickyPass.resetIfCtx(this.ctx);
        Dx12RenderProf.begin(Dx12RenderProf.BEGIN_CMD);
        Dx12Native.dx12BeginCommandList(this.ctx);
        Dx12RenderProf.end(Dx12RenderProf.BEGIN_CMD);
        this.listOpen = true;
        this.invalidatePipelineCache();
        return true;
    }

    public void settlePendingSubmit() {
        CommandEncoderSubmit.settlePendingSubmit(this, this.callbacks);
    }

    static boolean canRunCallback(long targetFence, long completedFence) {
        return targetFence > 0L && completedFence >= targetFence;
    }

    public void flushDeferredCallbacks() {
        this.callbacks.flushDeferred();
    }

    @Override
    public TransientMemory transientMemory() {
        return this.transientMemory;
    }

    Dx12RenderPassBackend acquireRenderPass(RenderPass.@Nullable RenderArea area,
        int targetW, int targetH, boolean hasDepth, long primaryColorTex, boolean flipY) {
        Dx12RenderPassBackend pass;
        if (!Dx12Native.LOG_VERBOSE && !this.reusablePassInUse) {
            pass = this.reusableRenderPass;
            if (pass == null) {
                pass = new Dx12RenderPassBackend(this.device, this, this.ctx,
                    area, targetW, targetH, hasDepth, primaryColorTex, flipY);
                this.reusableRenderPass = pass;
            } else {
                pass.reset(area, targetW, targetH, hasDepth, primaryColorTex, flipY);
            }
            this.reusablePassInUse = true;
        } else {
            pass = new Dx12RenderPassBackend(this.device, this, this.ctx,
                area, targetW, targetH, hasDepth, primaryColorTex, flipY);
        }
        this.currentRenderPass = pass;
        return pass;
    }

    @Override
    public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
        return this.passFactory.create(descriptor, this.stateCache);
    }

    @Override
    public void submitRenderPass() {
        Dx12RenderPassBackend pass = this.currentRenderPass;
        Dx12Native.dx12EndRenderPass(this.ctx);
        this.currentRenderPass = null;
        if (pass != null && pass == this.reusableRenderPass) {
            pass.clearPassRefs();
            this.reusablePassInUse = false;
        }
        CommandEncoderDiagnostics.onSubmitRenderPass(this.ctx, pass);
    }

    @Override
    public void clearColorTexture(GpuTexture colorTexture, Vector4fc clearColor) {
        this.stateCache.recordPendingColorClear(colorTexture, clearColor);
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor,
        GpuTexture depthTexture, double clearDepth) {
        this.stateCache.recordPendingColorClear(colorTexture, clearColor);
        this.stateCache.recordPendingDepthClear(depthTexture, clearDepth);
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor,
        GpuTexture depthTexture, double clearDepth, int regionX, int regionY,
        int regionWidth, int regionHeight, int mipLevel) {
        CommandEncoderOps.clearColorAndDepthRegion(this, this.stateCache, colorTexture, clearColor,
            depthTexture, clearDepth, regionX, regionY, regionWidth, regionHeight);
    }

    @Override
    public void clearDepthTexture(GpuTexture depthTexture, double clearDepth) {
        this.stateCache.recordPendingDepthClear(depthTexture, clearDepth);
    }

    @Override
    public void writeToBuffer(GpuBufferSlice destination, ByteBuffer data) {
        CommandEncoderOps.writeToBuffer(this, this.transientMemory, this.stateCache, destination, data);
    }

    @Override
    public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice target) {
        CommandEncoderOps.copyToBuffer(this, this.stateCache, source, target);
    }

    @Override
    public void writeToTexture(GpuTexture destination, ByteBuffer source, int mipLevel,
        int depthOrLayer, int destX, int destY, int width, int height) {
        CommandEncoderOps.writeToTexture(this, this.transientMemory, this.stateCache,
            destination, source, mipLevel, depthOrLayer, destX, destY, width, height);
    }

    @Override
    public void copyBufferToTexture(GpuBufferSlice source, int sourceX, int sourceY,
        int sourceWidth, int sourceHeight, GpuTexture destination, int destinationX,
        int destinationY, int copyWidth, int copyHeight, int mipLevel, int arrayLayer) {
        CommandEncoderOps.copyBufferToTexture(this, this.stateCache, source, sourceX, sourceY,
            sourceWidth, sourceHeight, destination, destinationX, destinationY,
            copyWidth, copyHeight, mipLevel, arrayLayer);
    }

    @Override
    public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination, long offset,
        Runnable callback, int mipLevel) {
        this.copyTextureToBuffer(source, destination, offset, callback, mipLevel,
            0, 0, source.getWidth(mipLevel), source.getHeight(mipLevel));
    }

    @Override
    public void copyTextureToBuffer(GpuTexture source, GpuBuffer destination, long offset,
        Runnable callback, int mipLevel, int x, int y, int width, int height) {
        CommandEncoderOps.copyTextureToBuffer(this, this.stateCache, this.callbacks,
            source, destination, offset, callback, mipLevel, x, y, width, height);
    }

    @Override
    public void copyTextureToTexture(GpuTexture source, GpuTexture destination, int mipLevel,
        int destX, int destY, int sourceX, int sourceY, int width, int height) {
        CommandEncoderOps.copyTextureToTexture(this, this.stateCache, source, destination,
            mipLevel, destX, destY, sourceX, sourceY, width, height);
    }

    @Override
    public GpuFence createFence() {
        final long target;
        if (this.pendingSubmit) {
            target = this.preSubmitQueueFence + 1L;
        } else if (this.listOpen) {
            target = Dx12Native.dx12GetFenceValue(this.ctx) + 1L;
        } else {
            target = Dx12Native.dx12GetFenceValue(this.ctx);
        }
        return this.fencePool.acquire(target);
    }

    @Override
    public void writeTimestamp(GpuQueryPool pool, int index) {
        Dx12StickyPass.flushIfOpen(this);
        this.ensureListOpen();
        Dx12Native.dx12WriteTimestamp(this.ctx, ((Dx12GpuQueryPool) pool).nativeHandle(), index);
    }

    void submitUploadSync() {
        CommandEncoderSubmit.submitUploadSync(this, this.stateCache, this.callbacks, this.transientMemory);
    }

    @Override
    public void submit() {
        CommandEncoderSubmit.submit(this, this.device, this.stateCache, this.callbacks, this.transientMemory);
    }

    void closeActiveRenderPass() {
        if (this.currentRenderPass != null) {
            Dx12Native.dx12EndRenderPass(this.ctx);
            if (this.currentRenderPass == this.reusableRenderPass) {
                this.currentRenderPass.clearPassRefs();
                this.reusablePassInUse = false;
            }
            this.currentRenderPass = null;
        }
    }

    public void close() {
        CommandEncoderSubmit.close(this, this.device, this.stateCache, this.callbacks, this.transientMemory);
    }
}
