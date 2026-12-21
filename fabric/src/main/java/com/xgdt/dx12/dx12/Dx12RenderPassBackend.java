package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.GpuQueryPool;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPass.RenderArea;
import com.mojang.blaze3d.systems.RenderPassBackend;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * D3D12 render pass backend（P6 draw 全链路）。
 *
 * 镜像官方 {@code VulkanRenderPass}：uniform/texture 暂存在本类 map 中，draw
 * 前按需 push 到原生瞬时描述符堆（{@link #pushDescriptors()}）；setPipeline
 * 绑定 withDepth/withoutDepth PSO；顶点/索引缓冲与 draw 命令直接下发 native。
 */
@Environment(EnvType.CLIENT)
public class Dx12RenderPassBackend implements RenderPassBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");

    private static final int USAGE_VERTEX = 0x20;
    private static final int USAGE_INDEX = 0x40;
    private static final int USAGE_UNIFORM = 0x80;
    private static final int USAGE_UNIFORM_TEXEL_BUFFER = 0x100;

    /** DEBUG: true 时强制所有 pass 使用 withoutDepth PSO（禁用深度测试/写入），用于排查黑屏是否由深度问题导致。 */
    private static final boolean DEBUG_DISABLE_DEPTH_TEST = false;

    /** Bounded spin duration before waitLock.wait() during async bundle join (default 200 us, clamped [0, 2000] us). */
    private static final long ASYNC_SPIN_NS = resolveAsyncSpinNs();

    private static long resolveAsyncSpinNs() {
        String s = System.getProperty("dx12.asyncSpinUs");
        if (s == null || s.isBlank()) {
            return 200_000L;
        }
        try {
            long us = Long.parseLong(s.trim());
            if (us < 0L) {
                us = 0L;
            } else if (us > 2_000L) {
                us = 2_000L;
            }
            return us * 1_000L;
        } catch (NumberFormatException ignored) {
            return 200_000L;
        }
    }

    private final @Nullable Dx12Device device;
    private final @Nullable Dx12CommandEncoderBackend encoder;
    private final long ctx;
    private @Nullable RenderArea renderArea;
    private int outputWidth;
    private int outputHeight;
    private boolean hasDepth;
    /** P27：本 pass 的 color[0] 纹理 native handle（用于图集合成后 dump 验证）。 */
    private long colorTargetHandle;
    /** P31：是否使用 shader Y-flip 变体管线（GUI 离屏 pass，由 CommandEncoder 根据 texture usage 判断）。 */
    private boolean flipY;
    private int pushedDebugGroups = 0;

    private @Nullable Dx12CompiledRenderPipeline pipeline;
    private boolean anyDescriptorDirty = false;
    private String[] uniformNames = new String[16];
    private GpuBufferSlice[] uniformValues = new GpuBufferSlice[16];
    private int uniformCount = 0;
    private @Nullable String lastUniformName = null;
    private int lastUniformSlot = -1;

    private String[] texNames = new String[16];
    private Dx12GpuTextureView[] texViews = new Dx12GpuTextureView[16];
    private Dx12GpuSampler[] texSamplers = new Dx12GpuSampler[16];
    private int texCount = 0;
    private @Nullable String lastTexName = null;
    private int lastTexSlot = -1;
    /** P22：帧计数，用于每帧打印一次 DynamicTransforms offset 诊断（确认 ring buffer rotate 生效）。 */
    private int frameCount = 0;
    private final RenderPass.UniformUploader uniformSetter = this::setUniform;

    // Java-side redundant state cache (invalidated on ExecuteBundle and construction).
    private long lastPipelineHandle = 0L;
    private boolean lastUseDepth = false;
    private final long[] lastVbHandles = new long[16];
    private final long[] lastVbOffsets = new long[16];
    private final int[] lastVbStrides = new int[16];
    private long lastIbHandle = 0L;
    private int lastIbType = -1;
    private boolean hasScissor = false;
    private int lastScissorX = 0;
    private int lastScissorY = 0;
    private int lastScissorW = 0;
    private int lastScissorH = 0;

    // Exact-length descriptor scratch arrays keyed by count (native calls GetArrayLength).
    private final DescriptorScratch[] descScratchPool = new DescriptorScratch[33];

    // Grow-on-demand primitive scratch arrays for tryParallelDrawMultipleIndexed.
    private long[] batchIdxBuf = EMPTY_LONG;
    private int[] batchIdxType = EMPTY_INT;
    private int[] batchIdxCount = EMPTY_INT;
    private int[] batchFirstIdx = EMPTY_INT;
    private int[] batchBaseVert = EMPTY_INT;
    private int[] batchVbSlot = EMPTY_INT;
    private long[] batchVbBuf = EMPTY_LONG;
    private long[] batchVbOff = EMPTY_LONG;
    private int[] batchVbStride = EMPTY_INT;
    private long[] batchBBuf = EMPTY_LONG;
    private long[] batchBOff = EMPTY_LONG;
    private long[] batchBLen = EMPTY_LONG;
    private long[] batchBView = EMPTY_LONG;
    private int[] batchBindingSlot = EMPTY_INT;
    private int[] batchCbvRoot = EMPTY_INT;
    private GpuBuffer[] batchBBufObj = EMPTY_BUF;
    private Dx12GpuTextureView[] batchBTexViewObj = EMPTY_TEX_VIEW;
    private long[] batchVarCbvBuf = EMPTY_LONG;
    private long[] batchVarCbvOff = EMPTY_LONG;
    private final LongSetScratch cbvVbSet = new LongSetScratch();
    private final LongSetScratch indexBufSet = new LongSetScratch();
    private final LongSetScratch texViewSet = new LongSetScratch();
    // Hoisted reusable parallel-batch synchronization scratch (render-thread owned).
    private long[] batchBundles = EMPTY_LONG;
    private final java.util.concurrent.atomic.AtomicBoolean batchFailed =
        new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicInteger batchRemaining =
        new java.util.concurrent.atomic.AtomicInteger();
    private final Object batchWaitLock = new Object();
    private ParallelBundleTask[] batchTasks = EMPTY_TASKS;

    // Reusable parallel-batch parameters written on render thread before ExecutorService.execute().
    private long pbAlloc;
    private long pbPool;
    private int pbFrameSlot;
    private long pbFrameValue;
    private long pbPipelineHandle;
    private boolean pbUseDepth;
    private boolean pbSharedDesc;
    private int pbBc;
    private int pbSlotsNeeded;
    private int[] pbBType;
    private long[] pbBBuf;
    private long[] pbBOff;
    private long[] pbBLen;
    private long[] pbBView;
    private long[] pbIdxBuf;
    private int[] pbIdxType;
    private int[] pbIdxCount;
    private int[] pbFirstIdx;
    private int[] pbBaseVert;
    private int[] pbVbSlot;
    private long[] pbVbBuf;
    private long[] pbVbOff;
    private int[] pbVbStride;

    private static final ParallelBundleTask[] EMPTY_TASKS = new ParallelBundleTask[0];

    private void runParallelBundlePartition(int worker, int start, int end) {
        final long[] bundles = batchBundles;
        final java.util.concurrent.atomic.AtomicBoolean failed = batchFailed;
        try {
            if (failed.get()) {
                return;
            }
            int count = end - start;
            if (count <= 0) {
                return;
            }
            // 一次性为本段分配 SRV 表槽位（CBV 走 root descriptor，不占槽）。
            int base = Dx12Native.dx12AsyncDescriptorAllocate(pbAlloc, pbFrameSlot,
                worker, pbSlotsNeeded);
            // P57：整段合并为单次 JNI（此前每 draw ~8 次穿越：bc 次写描述符 +
            // 取 GPU 句柄 + 根描述符表 + 索引/顶点缓冲 + DrawIndexed）。
            if (base < 0
                || !Dx12Native.dx12AsyncBundleBegin(pbPool, worker, pbFrameSlot,
                    pbFrameValue)
                || !Dx12Native.dx12AsyncBundleSetPipelineState(pbPool, worker,
                    pbPipelineHandle, pbUseDepth)
                || !(pbSharedDesc
                    ? Dx12Native.dx12AsyncBundleRecordPartitionShared(
                        pbAlloc, pbPool, worker, base, pbBc, start, count,
                        pbBType, pbBBuf, pbBOff, pbBLen, pbBView,
                        pbIdxBuf, pbIdxType, pbIdxCount, pbFirstIdx, pbBaseVert,
                        pbVbSlot, pbVbBuf, pbVbOff, pbVbStride)
                    : Dx12Native.dx12AsyncBundleRecordPartition(
                        pbAlloc, pbPool, worker, base, pbBc, start, count,
                        pbBType, pbBBuf, pbBOff, pbBLen, pbBView,
                        pbIdxBuf, pbIdxType, pbIdxCount, pbFirstIdx, pbBaseVert,
                        pbVbSlot, pbVbBuf, pbVbOff, pbVbStride))) {
                failed.set(true);
                return;
            }
            bundles[worker] = Dx12Native.dx12AsyncBundleEnd(pbPool, worker);
            if (bundles[worker] == 0) {
                failed.set(true);
            }
        } catch (Throwable t) {
            failed.set(true);
            if (Dx12Native.LOG_VERBOSE) {
                LOGGER.warn("parallel bundle worker {} failed", worker, t);
            }
        }
    }

    private final class ParallelBundleTask implements Runnable {
        final int worker;
        int start;
        int end;

        ParallelBundleTask(int worker) {
            this.worker = worker;
        }

        @Override
        public void run() {
            final java.util.concurrent.atomic.AtomicInteger remaining = batchRemaining;
            final Object waitLock = batchWaitLock;
            try {
                runParallelBundlePartition(this.worker, this.start, this.end);
            } finally {
                if (remaining.decrementAndGet() == 0) {
                    synchronized (waitLock) {
                        waitLock.notifyAll();
                    }
                }
            }
        }
    }

    private static final long[] EMPTY_LONG = new long[0];
    private static final int[] EMPTY_INT = new int[0];
    private static final GpuBuffer[] EMPTY_BUF = new GpuBuffer[0];
    private static final Dx12GpuTextureView[] EMPTY_TEX_VIEW = new Dx12GpuTextureView[0];

    private static final class DescriptorScratch {
        final int[] types;
        final long[] buffers;
        final long[] offsets;
        final long[] lengths;
        final int[] texelFormats;
        final long[] views;
        final long[] viewTexHandles;

        DescriptorScratch(int count) {
            this.types = new int[count];
            this.buffers = new long[count];
            this.offsets = new long[count];
            this.lengths = new long[count];
            this.texelFormats = new int[count];
            this.views = new long[count];
            this.viewTexHandles = new long[count];
        }
    }

    private static final class LongSetScratch {
        private long[] data = new long[16];
        private int size = 0;
        private final long[][] exactPool = new long[17][];

        void clear() {
            this.size = 0;
        }

        void add(long value) {
            final long[] arr = this.data;
            final int s = this.size;
            for (int i = 0; i < s; i++) {
                if (arr[i] == value) {
                    return;
                }
            }
            if (s == arr.length) {
                long[] grown = java.util.Arrays.copyOf(arr, s << 1);
                this.data = grown;
                grown[s] = value;
            } else {
                arr[s] = value;
            }
            this.size = s + 1;
        }

        long[] toExactArray() {
            final int s = this.size;
            if (s == 0) {
                return EMPTY_LONG;
            }
            long[] out;
            if (s < this.exactPool.length) {
                out = this.exactPool[s];
                if (out == null) {
                    out = new long[s];
                    this.exactPool[s] = out;
                }
                System.arraycopy(this.data, 0, out, 0, s);
                return out;
            }
            return java.util.Arrays.copyOf(this.data, s);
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

    private void ensureBatchCapacity(int n, int cells) {
        if (this.batchIdxBuf.length < n) {
            this.batchIdxBuf = new long[n];
            this.batchIdxType = new int[n];
            this.batchIdxCount = new int[n];
            this.batchFirstIdx = new int[n];
            this.batchBaseVert = new int[n];
            this.batchVbSlot = new int[n];
            this.batchVbBuf = new long[n];
            this.batchVbOff = new long[n];
            this.batchVbStride = new int[n];
            this.batchVarCbvBuf = new long[n];
            this.batchVarCbvOff = new long[n];
        }
        if (this.batchBBuf.length < cells) {
            this.batchBBuf = new long[cells];
            this.batchBOff = new long[cells];
            this.batchBLen = new long[cells];
            this.batchBView = new long[cells];
        }
    }

    private void ensureBindingScratch(int bc) {
        if (this.batchBindingSlot.length < bc) {
            this.batchBindingSlot = new int[bc];
            this.batchCbvRoot = new int[bc];
            this.batchBBufObj = new GpuBuffer[bc];
            this.batchBTexViewObj = new Dx12GpuTextureView[bc];
        }
    }

    private int findUniformSlot(String name) {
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

    private @Nullable GpuBufferSlice getUniform(String name) {
        int slot = this.findUniformSlot(name);
        return slot >= 0 ? this.uniformValues[slot] : null;
    }

    private void appendUniform(String name, GpuBufferSlice value) {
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

    private void putUniform(String name, GpuBufferSlice value) {
        int slot = this.findUniformSlot(name);
        if (slot >= 0) {
            this.uniformValues[slot] = value;
            return;
        }
        this.appendUniform(name, value);
    }

    private int findTexSlot(String name) {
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

    private @Nullable Dx12GpuTextureView getTextureView(String name) {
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

    private void invalidateCachedState() {
        if (this.encoder != null) {
            this.encoder.invalidatePipelineCache();
        }
        this.lastPipelineHandle = 0L;
        this.lastUseDepth = false;
        java.util.Arrays.fill(this.lastVbHandles, 0L);
        java.util.Arrays.fill(this.lastVbOffsets, -1L);
        java.util.Arrays.fill(this.lastVbStrides, 0);
        this.lastIbHandle = 0L;
        this.lastIbType = -1;
        this.hasScissor = false;
        this.anyDescriptorDirty = true;
    }

    /**
     * Wave 12A: direct ChunkSection draw uploader avoiding lambda indirection,
     * {@code setUniform}, and {@code findUniformSlot} in the terrain indirect batch path.
     * Falls back seamlessly if invoked by a non-DX12 caller.
     */
    public static final class ChunkSectionDrawUploader
        implements BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader> {
        public final int sectionIdx;

        public ChunkSectionDrawUploader(int sectionIdx) {
            this.sectionIdx = sectionIdx;
        }

        @Override
        public void accept(GpuBufferSlice[] slices, RenderPass.UniformUploader uploader) {
            uploader.upload("ChunkSection", slices[this.sectionIdx]);
        }
    }

    public Dx12RenderPassBackend(@Nullable Dx12Device device, long ctx,
        @Nullable RenderArea renderArea, int outputWidth, int outputHeight,
        boolean hasDepth, long colorTargetHandle, boolean flipY) {
        this(device, null, ctx, renderArea, outputWidth, outputHeight, hasDepth, colorTargetHandle, flipY);
    }

    public Dx12RenderPassBackend(@Nullable Dx12Device device,
        @Nullable Dx12CommandEncoderBackend encoder, long ctx,
        @Nullable RenderArea renderArea, int outputWidth, int outputHeight,
        boolean hasDepth, long colorTargetHandle, boolean flipY) {
        this.device = device;
        this.encoder = encoder;
        this.ctx = ctx;
        this.renderArea = renderArea;
        this.outputWidth = outputWidth;
        this.outputHeight = outputHeight;
        this.hasDepth = hasDepth;
        this.colorTargetHandle = colorTargetHandle;
        this.flipY = flipY;
        java.util.Arrays.fill(this.lastVbOffsets, -1L);
    }

    /** Reuses this pass object for the next non-reentrant render pass on the same encoder. */
    void reset(@Nullable RenderArea renderArea, int outputWidth, int outputHeight,
        boolean hasDepth, long colorTargetHandle, boolean flipY) {
        this.renderArea = renderArea;
        this.outputWidth = outputWidth;
        this.outputHeight = outputHeight;
        this.hasDepth = hasDepth;
        this.colorTargetHandle = colorTargetHandle;
        this.flipY = flipY;
        this.pushedDebugGroups = 0;
        this.pipeline = null;
        this.anyDescriptorDirty = false;
        this.uniformCount = 0;
        this.lastUniformName = null;
        this.lastUniformSlot = -1;
        this.texCount = 0;
        this.lastTexName = null;
        this.lastTexSlot = -1;
        this.frameCount = 0;
        this.hasScissor = false;
        if (this.encoder == null) {
            this.lastPipelineHandle = 0L;
            this.lastUseDepth = false;
            java.util.Arrays.fill(this.lastVbHandles, 0L);
            java.util.Arrays.fill(this.lastVbOffsets, -1L);
            java.util.Arrays.fill(this.lastVbStrides, 0);
            this.lastIbHandle = 0L;
            this.lastIbType = -1;
        }
    }

    /** Clears references to per-pass GPU objects after submitRenderPass so GC can reclaim them. */
    void clearPassRefs() {
        this.pipeline = null;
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

    /** P27：当前管线的 location 字符串（如 minecraft:pipeline/animate_sprite_blit）。 */
    @Nullable
    public String pipelineLocation() {
        Dx12CompiledRenderPipeline p = this.pipeline;
        if (p == null || p.info() == null || p.info().getLocation() == null) {
            return null;
        }
        return p.info().getLocation().toString();
    }

    /** P27：本 pass 的 color[0] 纹理 native handle。 */
    public long colorTargetHandle() {
        return this.colorTargetHandle;
    }

    /** P27：本 pass 的渲染输出尺寸（用于 dump tag 区分不同图集）。 */
    public int outputWidth() {
        return this.outputWidth;
    }

    public int outputHeight() {
        return this.outputHeight;
    }

    /** P27：本 pass 的 renderArea 目标区域（图集 blit 时为 sprite 在图集中的位置）。 */
    public int areaX() {
        return this.renderArea != null ? this.renderArea.x() : 0;
    }

    public int areaY() {
        return this.renderArea != null ? this.renderArea.y() : 0;
    }

    public int areaWidth() {
        return this.renderArea != null ? this.renderArea.width() : this.outputWidth;
    }

    public int areaHeight() {
        return this.renderArea != null ? this.renderArea.height() : this.outputHeight;
    }

    @Override
    public void pushDebugGroup(Supplier<String> label) {
        this.pushedDebugGroups++;
    }

    @Override
    public void popDebugGroup() {
        this.pushedDebugGroups--;
    }

    @Override
    public void writeTimestamp(GpuQueryPool pool, int index) {
        Dx12Native.dx12WriteTimestamp(this.ctx,
            ((Dx12GpuQueryPool) pool).nativeHandle(), index);
    }

    // -----------------------------------------------------------------------
    // Pipeline + descriptors
    // -----------------------------------------------------------------------

    @Override
    public void setPipeline(RenderPipeline pipeline) {
        Dx12Device device = this.device;
        if (device == null) {
            throw new IllegalStateException("No D3D12 device bound to this render pass");
        }
        Dx12RenderProf.begin(Dx12RenderProf.PSO_COMPILE);
        boolean deferredSky = SkyFarPlane.shouldUseDeferredPipeline(pipeline, this.flipY);
        Dx12CompiledRenderPipeline compiled = deferredSky
            ? device.getOrCompilePipeline(pipeline, this.flipY, true)
            : device.getOrCompilePipeline(pipeline, this.flipY);
        Dx12RenderProf.end(Dx12RenderProf.PSO_COMPILE);
        if (compiled == null || !compiled.isValid()) {
            throw new IllegalStateException(
                "Pipeline " + pipeline.getLocation() + " is not valid (shader compilation failed)");
        }
        Dx12CompiledRenderPipeline previous = this.pipeline;
        this.pipeline = compiled;
        // P22：desc.hasDepth 来自渲染 pass（是否有 depth attachment），但 PSO 变体选择
        // 应基于管线本身是否有 DepthStencilState。GUI 管线没有 depthStencilState，
        // 即使 pass 有 depth attachment 也不该启用深度测试（否则 withDepth PSO 的
        // GREATER_EQUAL 测试会丢弃所有 fragment → 黑屏）。
        boolean pipelineHasDepth = compiled.hasDepthStencilState();
        boolean useDepth = this.hasDepth && pipelineHasDepth;
        long handle = compiled.handle();
        boolean samePso = this.encoder != null
            ? (handle == this.encoder.lastPipelineHandle && useDepth == this.encoder.lastUseDepth)
            : (handle == this.lastPipelineHandle && useDepth == this.lastUseDepth);
        if (samePso) {
            if (previous != compiled) {
                this.anyDescriptorDirty = true;
            }
            return;
        }
        this.anyDescriptorDirty = true;
        boolean ok = Dx12Native.dx12SetPipeline(this.ctx, handle, useDepth);
        // P29：诊断打印仅在 DX12_LOG_VERBOSE=1 时输出，避免每帧同步 I/O。
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] setPipeline: " + pipeline.getLocation()
                    + " pso=" + Long.toHexString(handle)
                    + " passHasDepth=" + this.hasDepth + " pipelineHasDepth=" + pipelineHasDepth
                    + " useDepth=" + useDepth + " ok=" + ok);
        }
        if (!ok) {
            throw new IllegalStateException("dx12SetPipeline failed for " + pipeline.getLocation());
        }
        if (this.encoder != null) {
            this.encoder.lastPipelineHandle = handle;
            this.encoder.lastUseDepth = useDepth;
            this.encoder.invalidateDescriptorCache();
        } else {
            this.lastPipelineHandle = handle;
            this.lastUseDepth = useDepth;
        }
    }

    @Override
    public void bindTexture(String name, @Nullable GpuTextureView textureView,
        @Nullable GpuSampler sampler) {
        if (textureView == null || sampler == null) {
            if (textureView != null || sampler != null) {
                throw new IllegalArgumentException("Both texture and sampler must be null or non-null");
            }
            int slot = this.findTexSlot(name);
            if (slot >= 0) {
                // Leave slot in place with null value so cached slot indices never shift.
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

    @Override
    public void setUniform(String name, GpuBuffer value) {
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

    @Override
    public void setUniform(String name, GpuBufferSlice value) {
        // P22 诊断：检查 uniform 数据是否含 NaN/Inf（投影矩阵等异常值会污染着色器）。
        // P29：每帧多次 GPU buffer map + 扫描开销大，仅在 DX12_LOG_VERBOSE=1 时执行。
        if (Dx12Native.LOG_VERBOSE && value != null && value.length() >= 4) {
            try (GpuBufferSlice.MappedView mv = value.buffer().map(value.offset(),
                    Math.min(value.length(), 64L), true, false)) {
                java.nio.FloatBuffer fb = mv.data().order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                int limit = (int) Math.min(fb.remaining(), 16);
                for (int i = 0; i < limit; i++) {
                    if (fb.hasRemaining()) {
                        float fv = fb.get();
                        if (Float.isNaN(fv) || Float.isInfinite(fv)) {
                            long bufId = (value.buffer() instanceof Dx12GpuBuffer b)
                                ? b.handle() : 0L;
                            System.err.printf(
                                "[dx12-java] NaN uniform '%s' buf=%x idx=%d val=%s%n",
                                name, bufId, i,
                                Float.isNaN(fv) ? "NaN" : "Inf");
                            System.err.flush();
                        }
                    }
                }
            } catch (Exception e) {
                // map 失败（如 READONLY buffer）时忽略
            }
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

    /** 镜像官方 pushDescriptors：把当前 uniform/texture 写入原生瞬时描述符堆并绑定 root table。 */
    private void pushDescriptors() {
        if (!this.anyDescriptorDirty) {
            return;
        }
        this.anyDescriptorDirty = false;
        // P22：每进入一次 pushDescriptors 视为一帧的新绘制批次
        this.frameCount++;
        Dx12CompiledRenderPipeline pipeline = this.pipeline;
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
        // P16 诊断：首帧打印 binding 名称列表（P29：仅 verbose 模式输出）
        if (Dx12Native.LOG_VERBOSE && System.err instanceof java.io.PrintStream) {
            StringBuilder sb = new StringBuilder("[dx12-java] pushDesc pipeline=")
                .append(pipeline.info().getLocation()).append(" count=").append(count);
            for (int i = 0; i < count && i < 8; i++) {
                sb.append(" [").append(i).append("=").append(bTypes[i])
                    .append(":").append(bNames[i]).append("]");
            }
            System.err.println(sb);
            System.err.flush();
        }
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
                GpuBuffer buffer = value.buffer();
                buffers[i] = ((Dx12GpuBuffer) buffer).handle();
                offsets[i] = value.offset();
                lengths[i] = value.length();
                texelFormats[i] = 0;
                views[i] = 0L;
                viewTexHandles[i] = 0L;
                // P20：诊断 binding 的 buffer 句柄、offset 和长度（P29：仅 verbose）
                // P22：打印 DynamicTransforms 的 offset，验证 ring buffer rotate 是否生效
                if (Dx12Native.LOG_VERBOSE && System.err instanceof java.io.PrintStream) {
                    System.err.printf("[dx12-java] pushDesc binding[%d]: name=%s type=UNIFORM buf=%x off=%d len=%d heapType=?%n",
                        i, name, buffers[i], (int)offsets[i], (int)lengths[i]);
                    if ("DynamicTransforms".equals(name)) {
                        System.err.printf("[dx12-java] pushDesc DynamicTransforms: frame=%d off=%d buf=%x%n",
                            frameCount, (int)offsets[i], buffers[i]);
                    }
                    System.err.flush();
                }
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
                // P22：打印 Sampler0 view handle，验证纹理视图是否正常传递（P29：仅 verbose）
                if (Dx12Native.LOG_VERBOSE && "Sampler0".equals(name)
                    && System.err instanceof java.io.PrintStream) {
                    System.err.printf("[dx12-java] pushDesc Sampler0: frame=%d view=%x closed=%b fmt=%s w=%d h=%d%n",
                        frameCount, views[i], view.isClosed(),
                        tex.getFormat(), tex.getWidth(0), tex.getHeight(0));
                    System.err.flush();
                }
            } else {
                GpuBufferSlice value = requireUniform(name);
                GpuBuffer buffer = value.buffer();
                buffers[i] = ((Dx12GpuBuffer) buffer).handle();
                offsets[i] = value.offset();
                lengths[i] = value.length();
                texelFormats[i] = bTexelOrds[i];
                views[i] = 0L;
                viewTexHandles[i] = 0L;
            }
        }
        long pipelineHandle = pipeline.handle();
        if (this.encoder != null && this.encoder.matchesLastDescriptors(
                pipelineHandle, count, types, buffers, offsets, lengths, texelFormats, views)) {
            return;
        }
        if (!Dx12Native.dx12PushDescriptors(this.ctx, types, buffers, offsets, lengths, texelFormats, views)) {
            throw new IllegalStateException("dx12PushDescriptors failed");
        }
        if (this.encoder != null) {
            this.encoder.recordLastDescriptors(
                pipelineHandle, count, types, buffers, offsets, lengths, texelFormats, views,
                viewTexHandles);
        }
    }

    private GpuBufferSlice requireUniform(String name) {
        GpuBufferSlice value = this.getUniform(name);
        if (value == null) {
            throw new IllegalStateException("Uniform '" + name + "' was not set before draw");
        }
        GpuBuffer buffer = value.buffer();
        if (buffer.isClosed()) {
            throw new IllegalStateException("Uniform '" + name + "' buffer is closed");
        }
        return value;
    }

    // -----------------------------------------------------------------------
    // Scissor
    // -----------------------------------------------------------------------

    @Override
    public void enableScissor(int x, int y, int width, int height) {
        // RenderPass.enableScissor 沿用经典 OpenGL 约定：原点在左下角、Y 轴向上。
        // 调用方（GuiRenderer / GuiItemAtlas / RenderType 的 scissorState）传入的 y 已按
        // 该约定做过「GUI 自顶向下 → 自底向上」转换（如 window.height - bottom）。
        //
        // 而 D3D12 的 RSSetScissorRects 使用左上角原点、Y 轴向下，两者恰好互为垂直镜像，
        // 故此处必须再翻转一次（outputHeight - y - height）才能落到 D3D12 坐标系。
        // 若原样直通，裁剪区会沿屏幕中线镜像：列表项被上移裁剪（选中框缺上边框、首行文字
        // 被切），表现为「标签整体上移」。
        //
        // P31b：离屏图集 pass（flipY=true）例外——该 pass 的顶点已在 shader 里做过
        // gl_Position.y 取反，内容本身就被绘制到「垂直镜像」的位置，因此 scissor 必须
        // 与原样 GL 坐标保持一致，不能再翻转一次。GuiItemAtlas 的逐槽位 scissor 就是
        // 这种情况：若此处再翻转，16×16 的槽位裁剪区会与镜像后的绘制内容错开
        // （实测物品图集整张为空 → 创造模式物品栏所有格子无图标）。
        // 同理，GuiItemAtlas 的槽位 clear 区域在 native 侧也是原样直通，与此一致。
        int scissorY = this.flipY ? y : this.outputHeight - y - height;
        if (this.hasScissor && this.lastScissorX == x && this.lastScissorY == scissorY
            && this.lastScissorW == width && this.lastScissorH == height) {
            return;
        }
        if (!Dx12Native.dx12SetScissor(this.ctx, x, scissorY, width, height)) {
            LOGGER.error("dx12SetScissor failed ({} {} {} {})", x, scissorY, width, height);
            return;
        }
        this.hasScissor = true;
        this.lastScissorX = x;
        this.lastScissorY = scissorY;
        this.lastScissorW = width;
        this.lastScissorH = height;
    }

    @Override
    public void disableScissor() {
        RenderArea area = this.renderArea;
        if (area != null) {
            this.enableScissor(area.x(), area.y(), area.width(), area.height());
        } else {
            this.enableScissor(0, 0, this.outputWidth, this.outputHeight);
        }
    }

    // -----------------------------------------------------------------------
    // Vertex / index buffers + draws
    // -----------------------------------------------------------------------

    @Override
    public void setVertexBuffer(int slot, @Nullable GpuBufferSlice vertexBuffer) {
        if (vertexBuffer == null) {
            return;  // 与 Vulkan 语义一致：null 绑定不操作
        }
        this.setVertexBufferRaw(slot, vertexBuffer.buffer(), vertexBuffer.offset());
    }

    private void setVertexBufferRaw(int slot, GpuBuffer buffer, long vbOffset) {
        if (buffer.isClosed()) {
            throw new IllegalStateException("Vertex buffer at slot " + slot + " has been closed!");
        }
        if ((buffer.usage() & USAGE_VERTEX) == 0) {
            throw new IllegalStateException("Vertex buffer at slot " + slot + " doesn't have GpuBuffer.USAGE_VERTEX flag!");
        }
        Dx12CompiledRenderPipeline pipeline = this.pipeline;
        int stride = pipeline != null ? pipeline.vertexStride(slot) : 0;
        if (stride == 0) {
            throw new IllegalStateException(
                "setVertexBuffer: cannot derive stride for slot " + slot
                + " (pipeline=" + (pipeline != null ? pipeline.info().getLocation() : "null")
                + "), vertexFormatBindings is empty or slot out of range");
        }
        long handle = ((Dx12GpuBuffer) buffer).handle();
        final long[] vbHandles = this.encoder != null ? this.encoder.lastVbHandles : this.lastVbHandles;
        final long[] vbOffsets = this.encoder != null ? this.encoder.lastVbOffsets : this.lastVbOffsets;
        final int[] vbStrides = this.encoder != null ? this.encoder.lastVbStrides : this.lastVbStrides;
        if (slot >= 0 && slot < vbHandles.length
            && vbHandles[slot] == handle
            && vbOffsets[slot] == vbOffset
            && vbStrides[slot] == stride) {
            return;
        }
        // P22 诊断：记录顶点缓冲大小，用于排查 SizeInBytes 不足问题（P29：仅 verbose）
        if (Dx12Native.LOG_VERBOSE) {
            long bufSize = buffer.size();
            long vbRemaining = bufSize - vbOffset;
            System.err.printf("[dx12-java] setVB slot=%d stride=%d bufSize=%d offset=%d remaining=%d pipeline=%s%n",
                slot, stride, (int)bufSize, (int)vbOffset, (int)vbRemaining,
                pipeline != null ? pipeline.info().getLocation() : "null");
            System.err.flush();
        }
        if (!Dx12Native.dx12SetVertexBuffer(this.ctx, slot, handle, vbOffset, stride)) {
            throw new IllegalStateException("dx12SetVertexBuffer failed");
        }
        if (slot >= 0 && slot < vbHandles.length) {
            vbHandles[slot] = handle;
            vbOffsets[slot] = vbOffset;
            vbStrides[slot] = stride;
        }
    }

    @Override
    public void setIndexBuffer(GpuBuffer indexBuffer, IndexType indexType) {
        if (indexBuffer.isClosed()) {
            throw new IllegalStateException("Index buffer has been closed!");
        }
        if ((indexBuffer.usage() & USAGE_INDEX) == 0) {
            throw new IllegalStateException("Index buffer doesn't have GpuBuffer.USAGE_INDEX flag!");
        }
        long handle = ((Dx12GpuBuffer) indexBuffer).handle();
        int type = indexType == IndexType.INT ? 1 : 0;
        boolean sameIb = this.encoder != null
            ? (this.encoder.lastIbHandle == handle && this.encoder.lastIbType == type)
            : (this.lastIbHandle == handle && this.lastIbType == type);
        if (sameIb) {
            return;
        }
        if (!Dx12Native.dx12SetIndexBuffer(this.ctx, handle, type)) {
            throw new IllegalStateException("dx12SetIndexBuffer failed");
        }
        if (this.encoder != null) {
            this.encoder.lastIbHandle = handle;
            this.encoder.lastIbType = type;
        } else {
            this.lastIbHandle = handle;
            this.lastIbType = type;
        }
    }

    // ---- P3 插桩：绘制热路径的调用次数与主线程墙钟耗时（DX12_PROF=1 时由
    // Dx12CommandEncoderBackend 每 300 帧汇总打印并清零）。用于判断帧时间到底
    // 花在「mod 的绘制/提交路径」还是「MC 自身逻辑」上。
    public static long gProfMultiBatches = 0;      // drawMultipleIndexed 批次数
    public static long gProfMultiDraws = 0;        // 批次内 draw 总数
    public static long gProfMultiPathNs = 0;       // 批量入口主线程墙钟耗时
    public static long gProfDrawIndexedCalls = 0;  // drawIndexed 调用次数
    public static long gProfDrawIndexedNs = 0;     // drawIndexed（pushDescriptors + JNI）耗时
    // P3b：把并行批量路径拆成四段，定位主线程串行开销（8 worker 相对 4 worker 无收益，
    // 说明瓶颈在主线程串行段而非 worker 并行度）。
    public static long gProfBuildNs = 0;      // materialize + 逐 draw 参数/描述符取值
    public static long gProfPrepareNs = 0;    // dx12AsyncPrepare{CBV,Index,Texture} 三连 JNI
    public static long gProfWorkersNs = 0;    // dispatch 8 worker + CountDownLatch.await
    public static long gProfExecuteNs = 0;    // ExecuteBundle 回放
    public static long gProfFallbacks = 0;    // 并行录制失败回退串行次数
    // P62 诊断：统计区块批量内各 draw 是否共享顶点/索引缓冲。若共享，则可用
    // ExecuteIndirect（单次 indirect 覆盖整批，配合统一 VB/IB 绑定）替代逐 draw
    // 录制，直接消掉 workers（bundle 内 1086 次 DrawIndexed）那 0.24ms。
    public static long gProfSharedBatchDraws = 0; // 参与统计的 draw 总数
    public static long gProfSameVbBuf = 0;        // vbBuf[d]==vbBuf[0] 的 draw 数
    public static long gProfSameVbOff = 0;        // 且 vbOff[d]==vbOff[0]
    public static long gProfSameIbBuf = 0;        // idxBuf[d]==idxBuf[0]
    public static long gProfSameIdxType = 0;      // 且 idxType 一致
    public static long gProfBatches = 0;          // 走批量路径的批次数
    public static long gProfSharedDescBatches = 0; // 其中 blockUniform=true（P59 共享描述符）
    public static long gProfSingleBundles = 0;    // 其中单分区内联录制数
    public static long gProfSlotsTotal = 0;       // 累计描述符槽位需求
    // P62b：逐 binding 变异性 —— 决定描述符写入能否从 n*bc 降到 n*变动数。
    public static long gProfBcTotal = 0;          // Σ bc
    public static long gProfCbvVary = 0;          // 逐 draw 变化的 CBV 数
    public static long gProfCbvSame = 0;          // 逐 draw 不变的 CBV 数
    public static long gProfSrvVary = 0;          // 逐 draw 变化的 SRV 数
    public static long gProfSrvSame = 0;          // 逐 draw 不变的 SRV 数
    public static long gProfVbSlotSame = 0;       // vbSlot 全批一致的 draw 数
    // B（拆根签名）：SRV 汇入单个 descriptor table 后整段只写一份，要求整批 SRV
    // 绑定完全一致；不一致的批回退串行。此计数器统计回退批次数。
    public static long gProfSrvVaryFallbacks = 0;

    @Override
    public void drawIndexed(int indexCount, int instanceCount, int firstIndex,
        int vertexOffset, int firstInstance) {
        final long profT0 = Dx12Native.PROF ? System.nanoTime() : 0L;
        // P17 诊断：记录每次 drawIndexed 调用（P29：仅 verbose）
        if (Dx12Native.LOG_VERBOSE && System.err instanceof java.io.PrintStream) {
            // 尝试获取当前绑定的顶点缓冲信息
            int neededVerts = indexCount; // 最坏情况：每个 index 引用一个独立顶点
            System.err.println("[dx12-java] drawIndexed pipeline=" + pipeline.info().getLocation()
                + " count=" + indexCount + " inst=" + instanceCount
                + " first=" + firstIndex + " base=" + vertexOffset
                + " neededVerts~=" + neededVerts
                + (indexCount == 0 ? " [ZERO-COUNT!]" : ""));
            System.err.flush();
        }
        this.pushDescriptors();
        if (!Dx12Native.dx12DrawIndexed(this.ctx, indexCount, instanceCount,
            firstIndex, vertexOffset, firstInstance)) {
            throw new IllegalStateException("dx12DrawIndexed failed");
        }
        if (profT0 != 0L) {
            gProfDrawIndexedCalls++;
            gProfDrawIndexedNs += System.nanoTime() - profT0;
        }
    }

    @Override
    public void multiDrawIndexed(IntBuffer drawParameters, int instanceCount,
        int firstInstance, int drawCount) {
        if (drawCount >= INDIRECT_MIN_DRAWS && drawParameters.remaining() >= drawCount * 3) {
            final long profT0 = Dx12Native.PROF ? System.nanoTime() : 0L;
            this.ensureBatchCapacity(drawCount, 0);
            final int[] firstIdx = this.batchFirstIdx;
            final int[] idxCount = this.batchIdxCount;
            final int[] baseVert = this.batchBaseVert;
            for (int i = 0; i < drawCount; i++) {
                firstIdx[i] = drawParameters.get();
                idxCount[i] = drawParameters.get();
                baseVert[i] = drawParameters.get();
            }
            this.pushDescriptors();
            if (Dx12Native.dx12DrawIndexedIndirectBatch(this.ctx, idxCount, firstIdx, baseVert,
                drawCount, instanceCount, firstInstance)) {
                if (profT0 != 0L) {
                    gProfDrawIndexedCalls++;
                    gProfDrawIndexedNs += System.nanoTime() - profT0;
                }
                return;
            }
            for (int i = 0; i < drawCount; i++) {
                this.drawIndexed(idxCount[i], instanceCount, firstIdx[i], baseVert[i],
                    firstInstance);
            }
            return;
        }
        for (int i = 0; i < drawCount; i++) {
            int firstIndex = drawParameters.get();
            int indexCount = drawParameters.get();
            int baseVertex = drawParameters.get();
            this.drawIndexed(indexCount, instanceCount, firstIndex, baseVertex, firstInstance);
        }
    }

    @Override
    public void multiDrawIndexed(PointerBuffer firstIndexOffsets, IntBuffer indexCounts,
        IntBuffer vertexOffsets, int drawCount) {
        throw new UnsupportedOperationException(
            "multiDrawDirectSeparate is not supported by the D3D12 backend");
    }

    @Override
    public void drawIndexedIndirect(GpuBufferSlice commands, int drawCount) {
        this.pushDescriptors();
        if (!Dx12Native.dx12DrawIndexedIndirect(this.ctx,
            ((Dx12GpuBuffer) commands.buffer()).handle(), commands.offset(), drawCount)) {
            throw new IllegalStateException("dx12DrawIndexedIndirect failed");
        }
    }

    // -----------------------------------------------------------------------
    // P33：并行 bundle 录制（worker pool）
    // -----------------------------------------------------------------------

    /** 低于此批量时 ExecuteIndirect 构建开销高于收益，直接走串行路径。 */
    private static final int INDIRECT_MIN_DRAWS = 4;

    /** 低于此批量时并行调度开销高于收益，直接走串行路径。 */
    private static final int PARALLEL_MIN_DRAWS = 24;

    /**
     * P58：并行调度的固定开销（8 线程唤醒 + CountDownLatch）约 0.2ms/帧，且与 worker
     * 数无关（实测 4 worker 相对 8 worker 无收益）。因此当一批 draw 的 native 录制量
     * 不足以摊薄该开销时，改为「在调用线程内联录一个 bundle」——同样只走一次
     * {@code dx12AsyncBundleRecordPartition} JNI，但省去线程池往返。
     */
    private static final int SERIAL_BUNDLE_MAX_DRAWS = 2048;

    /** DX12_BUNDLE_MODE=serial/parallel 可强制单分区或并行分区；缺省按批量自适应。 */
    private static final int BUNDLE_MODE = parseBundleMode();

    private static int parseBundleMode() {
        String raw = System.getenv("DX12_BUNDLE_MODE");
        if (raw == null || raw.isBlank()) {
            raw = System.getProperty("dx12.bundleMode");
        }
        if (raw == null) {
            return 0;
        }
        raw = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (raw.equals("serial") || raw.equals("1")) {
            return 1;
        }
        if (raw.equals("parallel") || raw.equals("0")) {
            return -1;
        }
        return 0;
    }

    /** Reusable single-render-thread buffer to avoid per-call ArrayList allocation for non-List draw collections. */
    private final ArrayList<RenderPass.Draw<?>> scratchDrawBatch = new ArrayList<>();

    @SuppressWarnings({"unchecked", "rawtypes"})
    private <T> List<RenderPass.Draw<T>> materialize(Collection<RenderPass.Draw<T>> draws) {
        if (draws instanceof List<?>) {
            return (List<RenderPass.Draw<T>>) draws;
        }
        this.scratchDrawBatch.clear();
        this.scratchDrawBatch.addAll((Collection) draws);
        return (List) this.scratchDrawBatch;
    }

    /** 从当前 pipeline 的 vertexFormatBindings 推导 slot 的顶点步长；无法推导返回 0。 */
    private int vertexStrideFor(int slot) {
        Dx12CompiledRenderPipeline p = this.pipeline;
        if (p == null) {
            return 0;
        }
        var bindings = p.info().getVertexFormatBindings();
        if (bindings != null && slot < bindings.length && bindings[slot] != null) {
            return bindings[slot].getVertexSize();
        }
        return 0;
    }

    /**
     * 把整批 draw 按 worker 数切段：各 worker 在自己的描述符分区内写瞬时 CBV/SRV 并
     * 录制成 D3D12 BUNDLE，最后由主列表按原顺序 {@code ExecuteBundle} 回放。
     *
     * <p>bundle 内禁止 ResourceBarrier，因此本批用到的 CBV 缓冲与纹理视图先由主列表
     * 统一过渡（{@code dx12AsyncPrepare*}）。描述符互不重叠，worker 之间无数据竞争。
     *
     * @return true = 已并行录制并回放；false = 未处理，调用方须走串行路径
     */
    /**
     * Wave 12A: zero-lambda / zero-{@code setUniform} / zero-{@code findUniformSlot} fast path
     * for terrain {@link ChunkSectionDrawUploader} batches sharing one VB/IB and constant bindings.
     * Returns {@code false} without mutating {@code uniformValues} if any precondition fails.
     */
    private <T> boolean tryChunkSectionIndirectBatch(List<RenderPass.Draw<T>> draws,
        Dx12CompiledRenderPipeline pl, int[] bType, String[] bName, int bc,
        @Nullable GpuBuffer defaultIndexBuffer, @Nullable IndexType defaultIndexType,
        GpuBufferSlice[] slices, RenderPass.Draw<T> draw0, ChunkSectionDrawUploader csu0,
        long profP0) {
        final int n = draws.size();
        int chunkSectionBindingIdx = -1;
        int chunkSectionCbvRootIdx = -1;
        int cbvCounter = 0;
        for (int j = 0; j < bc; j++) {
            if (bType[j] == 0) {
                if ("ChunkSection".equals(bName[j])) {
                    chunkSectionBindingIdx = j;
                    chunkSectionCbvRootIdx = cbvCounter;
                }
                cbvCounter++;
            }
        }
        if (chunkSectionBindingIdx < 0 || chunkSectionCbvRootIdx < 0) {
            return false;
        }

        // Pre-validate all constant bindings once (everything except ChunkSection).
        for (int j = 0; j < bc; j++) {
            if (j == chunkSectionBindingIdx) {
                continue;
            }
            int t = bType[j];
            if (t == 0 || t == 2) {
                GpuBufferSlice value = this.getUniform(bName[j]);
                if (value == null || value.buffer().isClosed()) {
                    return false;
                }
            } else {
                Dx12GpuTextureView view = this.getTextureView(bName[j]);
                if (view == null || view.isClosed()) {
                    return false;
                }
            }
        }

        // Pre-validate IB, VB, stride, and draw 0's ChunkSection slice once.
        final GpuBuffer rawIb0 = draw0.indexBuffer();
        final GpuBuffer ib0 = rawIb0 != null ? rawIb0 : defaultIndexBuffer;
        final IndexType rawIt0 = draw0.indexType();
        final IndexType it0 = rawIt0 != null ? rawIt0 : defaultIndexType;
        if (ib0 == null || it0 == null || ib0.isClosed() || (ib0.usage() & USAGE_INDEX) == 0) {
            return false;
        }
        final GpuBuffer vb0Buf = draw0.vertexBuffer();
        final int slot0 = draw0.slot();
        final int stride0 = pl.vertexStride(slot0);
        if (stride0 == 0 || vb0Buf.isClosed() || (vb0Buf.usage() & USAGE_VERTEX) == 0) {
            return false;
        }
        final int slicesLen = slices.length;
        final int csIdx0 = csu0.sectionIdx;
        if (csIdx0 < 0 || csIdx0 >= slicesLen) {
            return false;
        }
        final GpuBufferSlice csSlice0 = slices[csIdx0];
        if (csSlice0 == null) {
            return false;
        }
        final GpuBuffer csBuf0 = csSlice0.buffer();
        if (csBuf0.isClosed()) {
            return false;
        }
        final long csOff0 = csSlice0.offset();
        if ((csOff0 & 255L) != 0L) {
            return false;
        }
        final long csLen0 = csSlice0.length();
        final long csHandle0 = ((Dx12GpuBuffer) csBuf0).handle();

        this.ensureBatchCapacity(n, 0);
        final long[] varCbvBuf = this.batchVarCbvBuf;
        final long[] varCbvOff = this.batchVarCbvOff;
        final int[] idxCount = this.batchIdxCount;
        final int[] firstIdx = this.batchFirstIdx;
        final int[] baseVert = this.batchBaseVert;

        varCbvBuf[0] = csHandle0;
        varCbvOff[0] = csOff0;
        idxCount[0] = draw0.indexCount();
        firstIdx[0] = draw0.firstIndex();
        baseVert[0] = draw0.baseVertex();

        GpuBuffer lastCsBuf = csBuf0;
        long lastCsHandle = csHandle0;
        final int maxCsIdx = slicesLen - 1;
        @SuppressWarnings("unchecked")
        final ArrayList<RenderPass.Draw<T>> arrayList =
            (draws instanceof ArrayList<?> al) ? (ArrayList<RenderPass.Draw<T>>) al : null;

        for (int d = 1; d < n; d++) {
            final RenderPass.Draw<T> draw = arrayList != null ? arrayList.get(d) : draws.get(d);
            if (!(draw.uniformUploaderConsumer() instanceof ChunkSectionDrawUploader csu)) {
                return false;
            }
            if (draw.indexBuffer() != rawIb0 || draw.indexType() != rawIt0
                || draw.slot() != slot0 || draw.vertexBuffer() != vb0Buf) {
                return false;
            }
            final int csIdx = csu.sectionIdx;
            if ((csIdx | (maxCsIdx - csIdx)) < 0) {
                return false;
            }
            final GpuBufferSlice csSlice = slices[csIdx];
            if (csSlice == null) {
                return false;
            }
            final GpuBuffer csBuf = csSlice.buffer();
            final long csHandle;
            if (csBuf == lastCsBuf) {
                csHandle = lastCsHandle;
            } else {
                if (csBuf.isClosed()) {
                    return false;
                }
                csHandle = ((Dx12GpuBuffer) csBuf).handle();
                lastCsBuf = csBuf;
                lastCsHandle = csHandle;
            }
            final long csOff = csSlice.offset();
            if ((csOff & 255L) != 0L || csSlice.length() != csLen0) {
                return false;
            }
            varCbvBuf[d] = csHandle;
            varCbvOff[d] = csOff;
            idxCount[d] = draw.indexCount();
            firstIdx[d] = draw.firstIndex();
            baseVert[d] = draw.baseVertex();
        }

        // Bind a valid ChunkSection slice before pushDescriptors() so pipeline validation passes.
        int csUniformSlot = this.findUniformSlot("ChunkSection");
        if (csUniformSlot >= 0) {
            this.uniformValues[csUniformSlot] = csSlice0;
        } else {
            this.appendUniform("ChunkSection", csSlice0);
        }
        this.anyDescriptorDirty = true;
        this.setIndexBuffer(ib0, it0);
        this.setVertexBufferRaw(slot0, vb0Buf, 0L);
        this.pushDescriptors();
        if (Dx12Native.dx12DrawIndexedIndirectCbvBatch(this.ctx, chunkSectionCbvRootIdx,
            varCbvBuf, varCbvOff, idxCount, firstIdx, baseVert, n, 1, 0)) {
            this.anyDescriptorDirty = true;
            if (this.encoder != null) {
                this.encoder.invalidateDescriptorCache();
            }
            if (profP0 != 0L) {
                long profEnd = System.nanoTime();
                gProfBuildNs += profEnd - profP0;
                gProfBatches++;
                gProfSharedDescBatches++;
            }
            return true;
        }
        return false;
    }

    private <T> boolean tryParallelDrawMultipleIndexed(List<RenderPass.Draw<T>> draws,
        @Nullable GpuBuffer defaultIndexBuffer, @Nullable IndexType defaultIndexType,
        T uniformArgument) {
        final int n = draws.size();
        if (n < INDIRECT_MIN_DRAWS) {
            return false;
        }
        Dx12CompiledRenderPipeline pl = this.pipeline;
        final int[] bType = pl.bindingTypes();
        final int bc = bType.length;
        if (bc == 0) {
            return false;
        }
        final long profP0 = Dx12Native.PROF ? System.nanoTime() : 0L;
        final String[] bName = pl.bindingNames();
        final RenderPass.Draw<T> draw0 = draws.get(0);
        if (uniformArgument instanceof GpuBufferSlice[] slices
            && draw0.uniformUploaderConsumer() instanceof ChunkSectionDrawUploader csu0
            && this.tryChunkSectionIndirectBatch(draws, pl, bType, bName, bc,
                defaultIndexBuffer, defaultIndexType, slices, draw0, csu0, profP0)) {
            return true;
        }
        final Dx12AsyncContext async = Dx12AsyncContext.get();
        final boolean canBundle = async != null && async.available()
            && n >= PARALLEL_MIN_DRAWS && !pl.hasTexelBuffer();

        // 每 (draw, binding) 的描述符取值；n*bc 以 long 计算，防 int 溢出
        final long cells = (long) n * bc;
        if (canBundle && cells > Integer.MAX_VALUE) {
            return false;
        }
        this.ensureBatchCapacity(n, canBundle ? (int) cells : bc);
        this.ensureBindingScratch(bc);
        final long[] idxBuf = this.batchIdxBuf;
        final int[] idxType = this.batchIdxType;
        final int[] idxCount = this.batchIdxCount;
        final int[] firstIdx = this.batchFirstIdx;
        final int[] baseVert = this.batchBaseVert;
        final int[] vbSlot = this.batchVbSlot;
        final long[] vbBuf = this.batchVbBuf;
        final long[] vbOff = this.batchVbOff;
        final int[] vbStride = this.batchVbStride;
        final long[] bBuf = this.batchBBuf;
        final long[] bOff = this.batchBOff;
        final long[] bLen = this.batchBLen;
        final long[] bView = this.batchBView;
        final int[] bindingSlot = this.batchBindingSlot;
        final int[] cbvRootOfBinding = this.batchCbvRoot;
        final GpuBuffer[] bBufObj = this.batchBBufObj;
        final Dx12GpuTextureView[] bTexViewObj = this.batchBTexViewObj;
        final long[] varCbvBuf = this.batchVarCbvBuf;
        final long[] varCbvOff = this.batchVarCbvOff;
        int cbvCounter = 0;
        for (int j = 0; j < bc; j++) {
            int t = bType[j];
            if (t == 0) {
                bindingSlot[j] = this.findUniformSlot(bName[j]);
                cbvRootOfBinding[j] = cbvCounter++;
            } else if (t == 2) {
                bindingSlot[j] = this.findUniformSlot(bName[j]);
                cbvRootOfBinding[j] = -1;
            } else {
                bindingSlot[j] = this.findTexSlot(bName[j]);
                cbvRootOfBinding[j] = -1;
            }
        }
        final LongSetScratch cbvVb = this.cbvVbSet;
        final LongSetScratch indexBuffers = this.indexBufSet;
        final LongSetScratch textureViews = this.texViewSet;
        if (canBundle) {
            cbvVb.clear();
            indexBuffers.clear();
            textureViews.clear();
        }
        // P59：检测整批 draw 的绑定是否完全一致（区块 renderGroup 的典型情形）。
        // 一致时描述符块只需写一份，每 draw 省掉 bc 次 CreateConstantBufferView/
        // CopyDescriptorsSimple 与一次 SetGraphicsRootDescriptorTable。
        boolean blockUniform = true;
        // B（拆根签名）：CBV 走 root descriptor（可逐 draw 变化），SRV 汇入单个
        // descriptor table 且整段只写一份 -> 只要求 SRV 在整批内恒定。
        boolean srvUniform = true;
        // Wave 3B：检测整批 draw 是否共享同一 VB/IB；配合 blockUniform 可直接走
        // 主列表 ExecuteIndirect 单次提交整批，完全绕过 bundle 录制。
        boolean vbIbUniform = true;
        // Wave 4B：检测是否恰好只有 1 个 CBV 根参数逐 draw 变化（区块典型情形）。
        int varyingCbvBinding = -1;
        int varyingCbvRootIdx = -1;
        int varyingCbvCount = 0;
        boolean varyingCbvValid = true;
        boolean hasVaryingTexel = false;

        final RenderPass.UniformUploader uniformSetter = this.uniformSetter;
        final GpuBufferSlice[] uniformVals = this.uniformValues;
        final Dx12GpuTextureView[] texViewVals = this.texViews;

        // Wave 11C: hoist draw 0 outside the hot loop to eliminate d==0/d>0 checks
        // and seed reference caches (lastCheckedIb/Vb, bBufObj/bTexObj, LongSetScratch).
        BiConsumer<T, RenderPass.UniformUploader> uploader0 = draw0.uniformUploaderConsumer();
        if (uploader0 != null) {
            uploader0.accept(uniformArgument, uniformSetter);
        }
        GpuBuffer rawIb0 = draw0.indexBuffer();
        final GpuBuffer firstIb = rawIb0 != null ? rawIb0 : defaultIndexBuffer;
        IndexType rawIt0 = draw0.indexType();
        final IndexType firstIbType = rawIt0 != null ? rawIt0 : defaultIndexType;
        if (firstIb == null || firstIbType == null
            || firstIb.isClosed() || (firstIb.usage() & USAGE_INDEX) == 0) {
            return false;
        }
        final long ibHandle0 = ((Dx12GpuBuffer) firstIb).handle();
        final int it0 = firstIbType == IndexType.INT ? 1 : 0;
        idxBuf[0] = ibHandle0;
        idxType[0] = it0;
        if (canBundle) {
            indexBuffers.add(ibHandle0);
        }
        idxCount[0] = draw0.indexCount();
        firstIdx[0] = draw0.firstIndex();
        baseVert[0] = draw0.baseVertex();

        final GpuBuffer vbBuffer0 = draw0.vertexBuffer();
        final int firstVbSlot = draw0.slot();
        final int vbStride0 = pl.vertexStride(firstVbSlot);
        if (vbStride0 == 0 || vbBuffer0.isClosed() || (vbBuffer0.usage() & USAGE_VERTEX) == 0) {
            return false;
        }
        final long vbHandle0 = ((Dx12GpuBuffer) vbBuffer0).handle();
        final long vbOff0 = 0L;
        vbSlot[0] = firstVbSlot;
        vbBuf[0] = vbHandle0;
        vbOff[0] = vbOff0;
        vbStride[0] = vbStride0;
        if (canBundle) {
            cbvVb.add(vbHandle0);
        }

        for (int j = 0; j < bc; j++) {
            int t = bType[j];
            int slot = bindingSlot[j];
            if (t == 0 || t == 2) {
                if (slot < 0) {
                    slot = this.findUniformSlot(bName[j]);
                    bindingSlot[j] = slot;
                }
                GpuBufferSlice value = slot >= 0 ? uniformVals[slot] : null;
                if (value == null) {
                    return false;
                }
                GpuBuffer buf = value.buffer();
                if (buf.isClosed()) {
                    return false;
                }
                long h = ((Dx12GpuBuffer) buf).handle();
                bBufObj[j] = buf;
                bBuf[j] = h;
                bOff[j] = value.offset();
                bLen[j] = value.length();
                if (canBundle) {
                    cbvVb.add(h);
                }
            } else {
                if (slot < 0) {
                    slot = this.findTexSlot(bName[j]);
                    bindingSlot[j] = slot;
                }
                Dx12GpuTextureView view = slot >= 0 ? texViewVals[slot] : null;
                if (view == null || view.isClosed()) {
                    return false;
                }
                bTexViewObj[j] = view;
                bView[j] = view.handle();
            }
        }

        GpuBuffer lastCheckedIb = firstIb;
        long lastCheckedIbHandle = ibHandle0;
        GpuBuffer lastCheckedVb = vbBuffer0;
        long lastCheckedVbHandle = vbHandle0;
        int lastVbSlot = firstVbSlot;
        int lastVbStride = vbStride0;

        for (int d = 1; d < n; d++) {
            RenderPass.Draw<T> draw = draws.get(d);
            BiConsumer<T, RenderPass.UniformUploader> uploader = draw.uniformUploaderConsumer();
            if (uploader != null) {
                uploader.accept(uniformArgument, uniformSetter);
            }
            GpuBuffer rawIb = draw.indexBuffer();
            GpuBuffer indexBuffer = rawIb != null ? rawIb : defaultIndexBuffer;
            IndexType rawIt = draw.indexType();
            IndexType indexType = rawIt != null ? rawIt : defaultIndexType;
            if (indexBuffer == null || indexType == null) {
                return false;
            }
            long ibHandle;
            if (indexBuffer == lastCheckedIb) {
                ibHandle = lastCheckedIbHandle;
            } else {
                if (indexBuffer.isClosed() || (indexBuffer.usage() & USAGE_INDEX) == 0) {
                    return false;
                }
                ibHandle = ((Dx12GpuBuffer) indexBuffer).handle();
                lastCheckedIb = indexBuffer;
                lastCheckedIbHandle = ibHandle;
            }
            int it = indexType == IndexType.INT ? 1 : 0;
            idxBuf[d] = ibHandle;
            idxType[d] = it;
            if (canBundle && ibHandle != ibHandle0) {
                indexBuffers.add(ibHandle);
            }
            idxCount[d] = draw.indexCount();
            firstIdx[d] = draw.firstIndex();
            baseVert[d] = draw.baseVertex();

            GpuBuffer vbBuffer = draw.vertexBuffer();
            int dSlot = draw.slot();
            int stride;
            if (dSlot == lastVbSlot) {
                stride = lastVbStride;
            } else {
                stride = pl.vertexStride(dSlot);
                if (stride == 0) {
                    return false;
                }
                lastVbSlot = dSlot;
                lastVbStride = stride;
            }
            long vbHandle;
            if (vbBuffer == lastCheckedVb) {
                vbHandle = lastCheckedVbHandle;
            } else {
                if (vbBuffer.isClosed() || (vbBuffer.usage() & USAGE_VERTEX) == 0) {
                    return false;
                }
                vbHandle = ((Dx12GpuBuffer) vbBuffer).handle();
                lastCheckedVb = vbBuffer;
                lastCheckedVbHandle = vbHandle;
            }
            long vbOffset = 0L;
            vbSlot[d] = dSlot;
            vbBuf[d] = vbHandle;
            vbOff[d] = vbOffset;
            vbStride[d] = stride;
            if (canBundle && vbHandle != vbHandle0) {
                cbvVb.add(vbHandle);
            }
            if (vbIbUniform && (ibHandle != ibHandle0 || it != it0
                || dSlot != firstVbSlot || vbHandle != vbHandle0
                || vbOffset != vbOff0 || stride != vbStride0)) {
                vbIbUniform = false;
                if (!canBundle) {
                    return false;
                }
            }

            if (canBundle) {
                int o = d * bc;
                for (int j = 0; j < bc; j++) {
                    int t = bType[j];
                    int slot = bindingSlot[j];
                    if (t == 0 || t == 2) {
                        if (slot < 0) {
                            slot = this.findUniformSlot(bName[j]);
                            bindingSlot[j] = slot;
                        }
                        GpuBufferSlice value = slot >= 0 ? uniformVals[slot] : null;
                        if (value == null) {
                            return false;
                        }
                        GpuBuffer buf = value.buffer();
                        long h;
                        if (buf == bBufObj[j]) {
                            h = bBuf[j];
                        } else {
                            if (buf.isClosed()) {
                                return false;
                            }
                            h = ((Dx12GpuBuffer) buf).handle();
                            if (h != bBuf[j]) {
                                cbvVb.add(h);
                            }
                        }
                        long off = value.offset();
                        long len = value.length();
                        bBuf[o + j] = h;
                        bOff[o + j] = off;
                        bLen[o + j] = len;
                        if (t == 0) {
                            if (j == varyingCbvBinding && varyingCbvValid) {
                                if ((off & 255L) != 0L || len != bLen[j]) {
                                    varyingCbvValid = false;
                                } else {
                                    varCbvBuf[d] = h;
                                    varCbvOff[d] = off;
                                }
                            } else if (h != bBuf[j] || off != bOff[j] || len != bLen[j]) {
                                blockUniform = false;
                                if (varyingCbvCount == 0) {
                                    varyingCbvBinding = j;
                                    varyingCbvRootIdx = cbvRootOfBinding[j];
                                    varyingCbvCount = 1;
                                    if ((bOff[j] & 255L) != 0L || (off & 255L) != 0L || len != bLen[j]) {
                                        varyingCbvValid = false;
                                    } else {
                                        long b0 = bBuf[j];
                                        long o0 = bOff[j];
                                        for (int k = 0; k < d; k++) {
                                            varCbvBuf[k] = b0;
                                            varCbvOff[k] = o0;
                                        }
                                        varCbvBuf[d] = h;
                                        varCbvOff[d] = off;
                                    }
                                } else if (varyingCbvBinding != j) {
                                    varyingCbvCount++;
                                    varyingCbvValid = false;
                                }
                            }
                        } else if (h != bBuf[j] || off != bOff[j] || len != bLen[j]) {
                            blockUniform = false;
                            hasVaryingTexel = true;
                        }
                    } else {
                        if (slot < 0) {
                            slot = this.findTexSlot(bName[j]);
                            bindingSlot[j] = slot;
                        }
                        Dx12GpuTextureView view = slot >= 0 ? texViewVals[slot] : null;
                        if (view == null) {
                            return false;
                        }
                        long vh;
                        if (view == bTexViewObj[j]) {
                            vh = bView[j];
                        } else {
                            if (view.isClosed()) {
                                return false;
                            }
                            vh = view.handle();
                            if (vh != bView[j]) {
                                blockUniform = false;
                                srvUniform = false;
                            }
                        }
                        bView[o + j] = vh;
                    }
                }
            } else {
                // !canBundle: check blockUniform or single varying CBV against draw 0.
                for (int j = 0; j < bc; j++) {
                    int t = bType[j];
                    int slot = bindingSlot[j];
                    if (t == 0 || t == 2) {
                        if (slot < 0) {
                            slot = this.findUniformSlot(bName[j]);
                            bindingSlot[j] = slot;
                        }
                        GpuBufferSlice value = slot >= 0 ? uniformVals[slot] : null;
                        if (value == null) {
                            return false;
                        }
                        GpuBuffer buf = value.buffer();
                        long h;
                        if (buf == bBufObj[j]) {
                            h = bBuf[j];
                        } else {
                            if (buf.isClosed()) {
                                return false;
                            }
                            h = ((Dx12GpuBuffer) buf).handle();
                        }
                        long off = value.offset();
                        long len = value.length();
                        if (t == 0) {
                            if (j == varyingCbvBinding) {
                                if ((off & 255L) != 0L || len != bLen[j]) {
                                    return false;
                                }
                                varCbvBuf[d] = h;
                                varCbvOff[d] = off;
                            } else if (h != bBuf[j] || off != bOff[j] || len != bLen[j]) {
                                blockUniform = false;
                                if (varyingCbvCount == 0) {
                                    varyingCbvBinding = j;
                                    varyingCbvRootIdx = cbvRootOfBinding[j];
                                    varyingCbvCount = 1;
                                    if ((bOff[j] & 255L) != 0L || (off & 255L) != 0L || len != bLen[j]) {
                                        return false;
                                    }
                                    long b0 = bBuf[j];
                                    long o0 = bOff[j];
                                    for (int k = 0; k < d; k++) {
                                        varCbvBuf[k] = b0;
                                        varCbvOff[k] = o0;
                                    }
                                    varCbvBuf[d] = h;
                                    varCbvOff[d] = off;
                                } else {
                                    return false;
                                }
                            }
                        } else if (h != bBuf[j] || off != bOff[j] || len != bLen[j]) {
                            return false;
                        }
                    } else {
                        if (slot < 0) {
                            slot = this.findTexSlot(bName[j]);
                            bindingSlot[j] = slot;
                        }
                        Dx12GpuTextureView view = slot >= 0 ? texViewVals[slot] : null;
                        if (view == null) {
                            return false;
                        }
                        if (view != bTexViewObj[j]) {
                            if (view.isClosed() || view.handle() != bView[j]) {
                                return false;
                            }
                        }
                    }
                }
            }
        }

        // Wave 3B：主列表 ExecuteIndirect 快速路径（不依赖 Dx12AsyncContext，
        // 也绕过 bundle 录制与 Prepare* 屏障）。
        if (vbIbUniform && blockUniform && firstIb != null && firstIbType != null) {
            this.setIndexBuffer(firstIb, firstIbType);
            this.setVertexBufferRaw(firstVbSlot, vbBuffer0, 0L);
            this.pushDescriptors();
            if (Dx12Native.dx12DrawIndexedIndirectBatch(this.ctx, idxCount, firstIdx, baseVert,
                n, 1, 0)) {
                if (profP0 != 0L) {
                    long profEnd = System.nanoTime();
                    gProfBuildNs += profEnd - profP0;
                    gProfBatches++;
                    gProfSharedDescBatches++;
                }
                return true;
            }
        }
        // Wave 4B：1 个 CBV 根参数逐 draw 变化的主列表 ExecuteIndirect 快速路径。
        // 所有恒定 CBV/SRV 先由 pushDescriptors() 绑定，命令签名逐 draw 只改写 varyingCbvRootIdx。
        if (vbIbUniform && srvUniform && !hasVaryingTexel
            && varyingCbvCount == 1 && varyingCbvValid && varyingCbvRootIdx >= 0
            && firstIb != null && firstIbType != null) {
            this.setIndexBuffer(firstIb, firstIbType);
            this.setVertexBufferRaw(firstVbSlot, vbBuffer0, 0L);
            this.pushDescriptors();
            if (Dx12Native.dx12DrawIndexedIndirectCbvBatch(this.ctx, varyingCbvRootIdx,
                varCbvBuf, varCbvOff, idxCount, firstIdx, baseVert, n, 1, 0)) {
                // ExecuteIndirect 逐 draw 覆盖了 GPU 上的 root CBV，强制下次 draw 重新 push。
                this.anyDescriptorDirty = true;
                if (this.encoder != null) {
                    this.encoder.invalidateDescriptorCache();
                }
                if (profP0 != 0L) {
                    long profEnd = System.nanoTime();
                    gProfBuildNs += profEnd - profP0;
                    gProfBatches++;
                    gProfSharedDescBatches++;
                }
                return true;
            }
        }
        if (!canBundle) {
            return false;
        }

        if (Dx12Native.PROF) {
            // P62 诊断：本批是否共享 VB/IB（第二遍纯比对，仅 PROF 时执行）。
            boolean sameVb = true;
            boolean sameVbOff = true;
            boolean sameIb = true;
            boolean sameType = true;
            boolean sameSlot = true;
            for (int d = 1; d < n; d++) {
                if (vbBuf[d] != vbBuf[0]) {
                    sameVb = false;
                }
                if (vbOff[d] != vbOff[0]) {
                    sameVbOff = false;
                }
                if (idxBuf[d] != idxBuf[0]) {
                    sameIb = false;
                }
                if (idxType[d] != idxType[0]) {
                    sameType = false;
                }
                if (vbSlot[d] != vbSlot[0]) {
                    sameSlot = false;
                }
            }
            gProfSharedBatchDraws += n;
            if (sameVb) {
                gProfSameVbBuf += n;
            }
            if (sameVb && sameVbOff) {
                gProfSameVbOff += n;
            }
            if (sameIb) {
                gProfSameIbBuf += n;
            }
            if (sameIb && sameType) {
                gProfSameIdxType += n;
            }
            if (sameSlot) {
                gProfVbSlotSame += n;
            }
            // P62b：统计每个 binding 是否逐 draw 变化（blockUniform 为 all-or-nothing，
            // 这里要的是逐 binding 明细：若只有 1 个 CBV 变化，则可把不变的 SRV 只写
            // 一份，描述符写入量从 n*bc 降到 n*变动数）。
            gProfBcTotal += bc;
            for (int j = 0; j < bc; j++) {
                boolean vary = false;
                for (int d = 1; d < n; d++) {
                    if (bType[j] == 0) {
                        if (bBuf[d * bc + j] != bBuf[j] || bOff[d * bc + j] != bOff[j]
                            || bLen[d * bc + j] != bLen[j]) {
                            vary = true;
                            break;
                        }
                    } else if (bView[d * bc + j] != bView[j]) {
                        vary = true;
                        break;
                    }
                }
                if (bType[j] == 0) {
                    if (vary) {
                        gProfCbvVary++;
                    } else {
                        gProfCbvSame++;
                    }
                } else if (vary) {
                    gProfSrvVary++;
                } else {
                    gProfSrvSame++;
                }
            }
        }

        // B（拆根签名）：SRV 汇入单个 descriptor table 且整段只写一份，要求整批 SRV
        // 绑定完全一致；否则回退串行（串行路径逐 draw 推送描述符，语义正确）。
        if (!srvUniform) {
            if (Dx12Native.PROF) {
                gProfSrvVaryFallbacks++;
            }
            return false;
        }
        // srvUniform 成立 => 整批 SRV 与 draw 0 一致，主列表过渡只需收集 draw 0 的
        // srvCount 个视图。
        for (int j = 0; j < bc; j++) {
            if (bType[j] != 0) {
                textureViews.add(bView[j]);
            }
        }

        final int frameSlot = async.frameSlot(this.ctx);
        final long frameValue = async.frameValue(this.ctx);
        if (frameSlot < 0 || frameValue < 0) {
            return false;
        }
        final long profP1 = Dx12Native.PROF ? System.nanoTime() : 0L;
        if (profP1 != 0L) gProfBuildNs += profP1 - profP0;
        // bundle 内禁止 barrier：本批所有 CBV 缓冲 / 顶点缓冲 / 索引缓冲 / 纹理视图
        // 先在主列表上完成过渡。过渡失败则说明主列表状态异常，直接回退串行
        // （串行路径会自行 transition）。
        if (!Dx12Native.dx12AsyncPrepareCBVBuffers(this.ctx, cbvVb.toExactArray())
            || !Dx12Native.dx12AsyncPrepareIndexBuffers(this.ctx, indexBuffers.toExactArray())
            || !Dx12Native.dx12AsyncPrepareTextureViews(this.ctx, textureViews.toExactArray())) {
            return false;
        }
        final long profP2 = Dx12Native.PROF ? System.nanoTime() : 0L;
        if (profP2 != 0L) gProfPrepareNs += profP2 - profP1;

        final long pool = async.bundlePool();
        final long alloc = async.descriptorAlloc();
        final long pipelineHandle = pl.handle();
        final boolean useDepth = this.hasDepth && pl.hasDepthStencilState();
        // B（拆根签名）：CBV 走 root descriptor，不占描述符堆槽位；每段（单分区内联或
        // 每个并行 worker）只需 srvCount 个槽放 SRV 表。故单分区几乎总能容纳整批。
        final boolean sharedDesc = blockUniform;
        int srvCount = 0;
        for (int j = 0; j < bc; j++) {
            if (bType[j] != 0) {
                srvCount++;
            }
        }
        // 分配器将 count==0 视为失败，用 1 兜底（无 SRV 的管线实际不写任何描述符）。
        final int slotsNeeded = Math.max(1, srvCount);
        final boolean singleBundle = BUNDLE_MODE > 0
            || (BUNDLE_MODE == 0 && n <= SERIAL_BUNDLE_MAX_DRAWS && slotsNeeded <= 2048);
        if (Dx12Native.PROF) {
            gProfBatches++;
            if (sharedDesc) {
                gProfSharedDescBatches++;
            }
            if (singleBundle) {
                gProfSingleBundles++;
            }
            gProfSlotsTotal += slotsNeeded;
        }
        int workerCount = singleBundle ? 1
            : (n >= 2 ? Math.max(1, Math.min(async.workerCount(), Math.max(2, n / 512))) : 1);
        if (workerCount == 1) {
            // P58：单分区——在调用线程内联录一个 bundle。与并行路径共用同一条
            // 录制原语 + 同一描述符分区，只是省掉线程池往返。
            long bundle = 0;
            boolean ok = false;
            try {
                final int base = Dx12Native.dx12AsyncDescriptorAllocate(alloc, frameSlot, 0,
                    (int) slotsNeeded);
                ok = base >= 0
                    && Dx12Native.dx12AsyncBundleBegin(pool, 0, frameSlot, frameValue)
                    && Dx12Native.dx12AsyncBundleSetPipelineState(pool, 0, pipelineHandle,
                        useDepth)
                    && (blockUniform
                        ? Dx12Native.dx12AsyncBundleRecordPartitionShared(alloc, pool, 0, base,
                            bc, 0, n,
                            bType, bBuf, bOff, bLen, bView,
                            idxBuf, idxType, idxCount, firstIdx, baseVert,
                            vbSlot, vbBuf, vbOff, vbStride)
                        : Dx12Native.dx12AsyncBundleRecordPartition(alloc, pool, 0, base, bc,
                            0, n,
                            bType, bBuf, bOff, bLen, bView,
                            idxBuf, idxType, idxCount, firstIdx, baseVert,
                            vbSlot, vbBuf, vbOff, vbStride));
                if (ok) {
                    bundle = Dx12Native.dx12AsyncBundleEnd(pool, 0);
                }
            } catch (Throwable t) {
                bundle = 0;
            }
            if (!ok || bundle == 0) {
                Dx12Native.dx12AsyncBundleEnd(pool, 0);  // 复位录制器
                if (Dx12Native.PROF) gProfFallbacks++;
                // P62：worker 0 分区每帧仅 3072 槽（24576/8），而单分区内联录制是
                // bump 累积的——一帧内多批（区块 3 批 × ~2032 槽 ≈ 6100）必然把区域
                // 耗尽 → 此前直接 return false 会掉进「全串行逐 draw JNI」路径
                // （每 draw 一次 pushDescriptors + 3 次 JNI），实测 drawIndexedCalls
                // 从 13/帧暴涨到 345/帧。改为升级到真正的并行分区（各 worker 独立
                // 区域），代价仅 ~0.2ms 调度开销，远低于串行逐 draw。
                workerCount = n >= 2
                    ? Math.max(1, Math.min(async.workerCount(), Math.max(2, n / 512)))
                    : Math.max(2, Math.min(async.workerCount(), n));
                if (Dx12Native.LOG_VERBOSE) {
                    LOGGER.warn("drawMultipleIndexed: single-bundle alloc failed,"
                        + " escalating to parallel (draws={}, bindings={}, frameSlot={})",
                        n, bc, frameSlot);
                }
            } else {
                final long profRec = Dx12Native.PROF ? System.nanoTime() : 0L;
                if (profRec != 0L) gProfWorkersNs += profRec - profP2;
                if (!Dx12Native.dx12ExecuteBundle(this.ctx, bundle)) {
                    throw new IllegalStateException("dx12ExecuteBundle failed (single bundle)");
                }
                if (profRec != 0L) gProfExecuteNs += System.nanoTime() - profRec;
                // bundle 内改写了根描述符表/PSO/VB/IB 等父列表状态，强制失效所有缓存。
                this.invalidateCachedState();
                return true;
            }
        }
        final int perWorker = (n + workerCount - 1) / workerCount;
        if (this.batchBundles.length < workerCount) {
            this.batchBundles = new long[workerCount];
        } else {
            java.util.Arrays.fill(this.batchBundles, 0, workerCount, 0L);
        }
        final long[] bundles = this.batchBundles;
        final java.util.concurrent.atomic.AtomicBoolean failed = this.batchFailed;
        failed.set(false);
        final java.util.concurrent.atomic.AtomicInteger remaining = this.batchRemaining;
        remaining.set(workerCount - 1);
        final Object waitLock = this.batchWaitLock;
        java.util.concurrent.ExecutorService poolExec = async.workers();
        if (poolExec == null) {
            return false;
        }
        if (this.batchTasks.length < workerCount) {
            ParallelBundleTask[] grown = new ParallelBundleTask[workerCount];
            System.arraycopy(this.batchTasks, 0, grown, 0, this.batchTasks.length);
            for (int w = this.batchTasks.length; w < workerCount; w++) {
                grown[w] = new ParallelBundleTask(w);
            }
            this.batchTasks = grown;
        }
        this.pbAlloc = alloc;
        this.pbPool = pool;
        this.pbFrameSlot = frameSlot;
        this.pbFrameValue = frameValue;
        this.pbPipelineHandle = pipelineHandle;
        this.pbUseDepth = useDepth;
        this.pbSharedDesc = sharedDesc;
        this.pbBc = bc;
        this.pbSlotsNeeded = slotsNeeded;
        this.pbBType = bType;
        this.pbBBuf = bBuf;
        this.pbBOff = bOff;
        this.pbBLen = bLen;
        this.pbBView = bView;
        this.pbIdxBuf = idxBuf;
        this.pbIdxType = idxType;
        this.pbIdxCount = idxCount;
        this.pbFirstIdx = firstIdx;
        this.pbBaseVert = baseVert;
        this.pbVbSlot = vbSlot;
        this.pbVbBuf = vbBuf;
        this.pbVbOff = vbOff;
        this.pbVbStride = vbStride;
        for (int w = 1; w < workerCount; w++) {
            ParallelBundleTask task = this.batchTasks[w];
            task.start = w * perWorker;
            task.end = Math.min(n, task.start + perWorker);
            poolExec.execute(task);
        }
        // 在渲染线程内联执行分区 0（worker 0），避免一次线程池派发与睡眠唤醒开销。
        this.runParallelBundlePartition(0, 0, Math.min(n, perWorker));
        boolean interrupted = false;
        if (remaining.get() > 0) {
            final boolean profJoin = Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE;
            // 先短时间有界自旋（默认 ~250 µs），避免瞬时 worker 抖动触发 0.5–1.5 ms OS wait/notify 尾延迟。
            final long spinStartNs = System.nanoTime();
            final long spinBudgetNs = ASYNC_SPIN_NS;
            int spin = 0;
            while (remaining.get() > 0) {
                Thread.onSpinWait();
                if ((++spin & 0x3F) == 0 && System.nanoTime() - spinStartNs >= spinBudgetNs) {
                    break;
                }
            }
            if (remaining.get() > 0) {
                synchronized (waitLock) {
                    while (remaining.get() > 0) {
                        try {
                            waitLock.wait();
                        } catch (InterruptedException e) {
                            interrupted = true;
                            failed.set(true);
                        }
                    }
                }
            }
            if (profJoin) {
                Dx12RenderProf.recordStageNs(Dx12RenderProf.ASYNC_JOIN, System.nanoTime() - spinStartNs);
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        final long profP3 = Dx12Native.PROF ? System.nanoTime() : 0L;
        if (profP3 != 0L) gProfWorkersNs += profP3 - profP2;

        if (failed.get()) {
            // 丢弃已录制的 bundle，交回串行路径重录（分区内的描述符随后会被覆盖）。
            for (int w = 0; w < workerCount; w++) {
                if (bundles[w] == 0) {
                    Dx12Native.dx12AsyncBundleEnd(pool, w);
                }
            }
            Dx12AsyncContext.countFallback();
            if (Dx12Native.PROF) gProfFallbacks++;
            if (Dx12Native.LOG_VERBOSE) {
                LOGGER.warn("drawMultipleIndexed: parallel recording failed, falling back to serial"
                    + " (draws={}, bindings={}, worker={}/{})", n, bc, frameSlot, workerCount);
            }
            return false;
        }
        for (int w = 0; w < workerCount; w++) {
            if (bundles[w] != 0 && !Dx12Native.dx12ExecuteBundle(this.ctx, bundles[w])) {
                // 已经回放了一部分 bundle，不能再回退串行（会重复绘制），直接抛错。
                throw new IllegalStateException("dx12ExecuteBundle failed for worker " + w);
            }
        }
        if (Dx12Native.PROF) gProfExecuteNs += System.nanoTime() - profP3;
        // bundle 内改写了根描述符表/PSO/VB/IB 等父列表状态，强制失效所有缓存，
        // 让后续 draw 重新下发状态与描述符（否则会复用 bundle 留下的状态）。
        this.invalidateCachedState();
        return true;
    }

    @Override
    public <T> void drawMultipleIndexed(Collection<RenderPass.Draw<T>> draws,
        @Nullable GpuBuffer defaultIndexBuffer, @Nullable IndexType defaultIndexType,
        Collection<String> dynamicUniforms, T uniformArgument) {
        if (this.pipeline == null || !this.pipeline.isValid()) {
            throw new IllegalStateException("drawMultipleIndexed called without a valid pipeline");
        }
        final long profT0 = Dx12Native.PROF ? System.nanoTime() : 0L;
        List<RenderPass.Draw<T>> batch = this.materialize(draws);
        final boolean usedScratch = batch == (List<?>) this.scratchDrawBatch;
        final int batchSize = batch.size();
        try {
            // P33：批量足够大时走并行 bundle 录制（worker pool）；任何条件不满足或录制失败
            // 都回退到下面的串行路径，保证功能等价。
            boolean parallel = this.tryParallelDrawMultipleIndexed(batch, defaultIndexBuffer,
                defaultIndexType, uniformArgument);
            if (!parallel) {
                for (RenderPass.Draw<T> draw : batch) {
                    BiConsumer<T, RenderPass.UniformUploader> uploader = draw.uniformUploaderConsumer();
                    if (uploader != null) {
                        uploader.accept(uniformArgument, this.uniformSetter);
                    }
                    GpuBuffer indexBuffer = draw.indexBuffer() != null ? draw.indexBuffer() : defaultIndexBuffer;
                    IndexType indexType = draw.indexType() != null ? draw.indexType() : defaultIndexType;
                    if (indexBuffer == null || indexType == null) {
                        throw new IllegalStateException("No index buffer was set for draw");
                    }
                    this.setIndexBuffer(indexBuffer, indexType);
                    GpuBuffer vbBuf = draw.vertexBuffer();
                    this.setVertexBufferRaw(draw.slot(), vbBuf, 0L);
                    // P22 诊断：打印每个 Draw 的顶点缓冲信息（P29：仅 verbose）
                    if (Dx12Native.LOG_VERBOSE) {
                        long vbBufSize = vbBuf.size();
                        System.err.printf("[dx12-java] drawMulti slot=%d idxCount=%d vbBufSize=%d vbOff=0 vbLen=%d pipeline=%s%n",
                            draw.slot(), draw.indexCount(), (int)vbBufSize, (int)vbBufSize,
                            this.pipeline.info().getLocation());
                        System.err.flush();
                    }
                    this.pushDescriptors();
                    this.drawIndexed(draw.indexCount(), 1, draw.firstIndex(), draw.baseVertex(), 0);
                }
            }
        } finally {
            if (usedScratch) {
                this.scratchDrawBatch.clear();
            }
        }
        if (profT0 != 0L) {
            gProfMultiBatches++;
            gProfMultiDraws += batchSize;
            gProfMultiPathNs += System.nanoTime() - profT0;
        }
    }

    @Override
    public void draw(int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
        // P22 诊断：记录非索引 draw（DrawInstanced 路径，P29：仅 verbose）
        if (Dx12Native.LOG_VERBOSE && System.err instanceof java.io.PrintStream) {
            System.err.println("[dx12-java] draw (non-indexed) pipeline=" + pipeline.info().getLocation()
                + " vertCount=" + vertexCount + " inst=" + instanceCount
                + " first=" + firstVertex);
            System.err.flush();
        }
        this.pushDescriptors();
        if (!Dx12Native.dx12Draw(this.ctx, vertexCount, instanceCount, firstVertex, firstInstance)) {
            throw new IllegalStateException("dx12Draw failed");
        }
    }

    @Override
    public void multiDraw(IntBuffer drawParameters, int instanceCount, int firstInstance,
        int drawCount) {
        for (int i = 0; i < drawCount; i++) {
            int firstVertex = drawParameters.get();
            int vertexCount = drawParameters.get();
            this.draw(vertexCount, instanceCount, firstVertex, firstInstance);
        }
    }

    @Override
    public void multiDraw(IntBuffer firstVertices, IntBuffer vertexCounts, int drawCount) {
        throw new UnsupportedOperationException(
            "multiDrawDirectSeparate is not supported by the D3D12 backend");
    }

    @Override
    public void drawIndirect(GpuBufferSlice commands, int drawCount) {
        this.pushDescriptors();
        if (!Dx12Native.dx12DrawIndirect(this.ctx,
            ((Dx12GpuBuffer) commands.buffer()).handle(), commands.offset(), drawCount)) {
            throw new IllegalStateException("dx12DrawIndirect failed");
        }
    }
}
