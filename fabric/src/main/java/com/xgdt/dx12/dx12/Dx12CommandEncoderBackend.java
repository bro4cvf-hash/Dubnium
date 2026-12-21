package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.systems.GpuQueryPool;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.systems.TransientMemory;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.joml.Vector4fc;
import org.jspecify.annotations.Nullable;

/**
 * D3D12 {@link CommandEncoderBackend}, mirroring the official
 * {@code VulkanCommandEncoder}.
 *
 * The native context owns two command allocators + a fence. {@link #submit()}
 * executes the recorded command list, signals the fence, and waits for the
 * value-2 completion (vanilla double-buffered submit).
 *
 * P3 scope: submit / copy / clear / render-pass lifecycle / timestamp queries.
 * Draw commands arrive with the P4 pipeline layer.
 */
@Environment(EnvType.CLIENT)
public class Dx12CommandEncoderBackend implements CommandEncoderBackend {
    private final long ctx;
    private final @Nullable Dx12Device device;
    private final Dx12TransientMemory transientMemory;
    /**
     * 读回回调（截图用）延迟执行队列。{@code targetQueueFence} 为该回调对应拷贝命令列表
     * **实际提交后**所 signal 的队列 fence 值；入队时尚未提交，因此初始为 {@code 0L}、
     * {@code submitted=false}，绝不能在入队时抓取上一次提交的 fence 值。
     */
    private final List<PendingCallback> pendingCallbacks = new ArrayList<>();
    private static final class PendingCallback {
        final Runnable runnable;
        long targetQueueFence;
        boolean submitted;

        PendingCallback(Runnable runnable) {
            this.runnable = runnable;
        }
    }
    private @Nullable Dx12RenderPassBackend currentRenderPass;
    // Reusable active render pass instance (single-threaded, non-reentrant; skipped in LOG_VERBOSE for P27 dumps).
    private @Nullable Dx12RenderPassBackend reusableRenderPass;
    private boolean reusablePassInUse = false;
    /**
     * P42：标记当前 submit() 走的是 ASYNC 路径。
     * P33 fix：命令列表的 begin / allocator reset 现在由**主线程**在帧开始时负责
     * （{@link #ensureListOpen()} → dx12BeginCommandList，内部按 fenceValue-2 等待
     * allocator 不再被 GPU 占用）。渲染线程只做 Close + ExecuteCommandLists + Present，
     * 因此不会与主线程的录制竞争同一 allocator。
     */
    private boolean inAsyncSubmit = false;
    /**
     * P61（多帧飞行-延迟结算）：本帧提交已交给渲染线程、但尚未结算完成。
     *
     * <p>原实现在 submit() 末尾阻塞等待 dx12AsyncRenderWaitComplete（渲染线程
     * Close+Execute+Signal，实测 0.09-0.11ms/帧），该等待落在帧关键路径上。
     * 现在改为把结算推迟到下一帧真正开始录制时（{@link #ensureListOpen()}）——
     * 中间隔着 MC 的 extract（P50 实测 0.19-0.28ms），渲染线程早已完成提交，
     * 主线程基本不再阻塞。
     */
    private boolean pendingSubmit = false;
    // W11-B: snapshot of queueFenceValue immediately before handing the frame to renderThreadFunc,
    // so createFence() during pendingSubmit targets the exact fence value this submit will signal.
    private long preSubmitQueueFence = 0L;
    private boolean listOpen = false;
    private boolean needsNativeListCheck = false;
    // Cross-pass PSO + IA cache: D3D12 preserves bound PSO/root sig/VB/IB across OMSetRenderTargets.
    long lastPipelineHandle = 0L;
    boolean lastUseDepth = false;
    final long[] lastVbHandles = new long[16];
    final long[] lastVbOffsets = new long[16];
    final int[] lastVbStrides = new int[16];
    long lastIbHandle = 0L;
    int lastIbType = -1;
    // Cross-pass descriptor cache (invalidated on pipeline/root-sig change, bundle execute,
    // indirect root-CBV rewrite, or resource transition via copy/write/clear/render-pass).
    boolean lastDescValid = false;
    long lastDescPipelineHandle = 0L;
    int lastDescCount = 0;
    int[] lastDescTypes = EMPTY_INTS;
    long[] lastDescBuffers = EMPTY_LONGS;
    long[] lastDescOffsets = EMPTY_LONGS;
    long[] lastDescLengths = EMPTY_LONGS;
    int[] lastDescTexelFormats = EMPTY_INTS;
    long[] lastDescViews = EMPTY_LONGS;
    long[] lastDescViewTexHandles = EMPTY_LONGS;
    // Deferred full-texture clears (zero-allocation fixed arrays).
    private static final int MAX_PENDING_COLOR_CLEARS = 8;
    private final long[] pendingColorClearHandles = new long[MAX_PENDING_COLOR_CLEARS];
    private final int[] pendingColorClearWidths = new int[MAX_PENDING_COLOR_CLEARS];
    private final int[] pendingColorClearHeights = new int[MAX_PENDING_COLOR_CLEARS];
    private final float[] pendingColorClearRGBA = new float[MAX_PENDING_COLOR_CLEARS * 4];
    private int pendingColorClearCount = 0;
    private long pendingDepthClearHandle = 0L;
    private int pendingDepthClearWidth = 0;
    private int pendingDepthClearHeight = 0;
    private double pendingDepthClearValue = 0.0;
    private static final int CACHED_COLOR_SLOTS = 4;
    private static final long[] EMPTY_LONGS = new long[0];
    private static final int[] EMPTY_INTS = new int[0];
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final float[] EMPTY_FLOATS = new float[0];
    private final long[][] scratchColorTextures = new long[CACHED_COLOR_SLOTS][];
    private final int[][] scratchColorMips = new int[CACHED_COLOR_SLOTS][];
    private final byte[][] scratchColorClearFlags = new byte[CACHED_COLOR_SLOTS][];
    private final float[][] scratchClearColors = new float[CACHED_COLOR_SLOTS][];
    /** P27：图集合成 pass 结束后 dump 图集纹理（定位按钮纹理错乱）。 */
    private static final int MAX_ATLAS_DUMPS = 14;
    private static final java.util.Set<Long> gDumpedAtlas = new java.util.HashSet<>();
    /**
     * P27: 按 ctx 记录待 submit 后 dump 的图集 pass。
     * 必须按 ctx 分组 + 只消费自己 ctx 的列表：atlas 上传（uploadInitialContents）在
     * 一次性 encoder 上连续创建多个 blit/interpolate pass，若用单一 pending 会被后续
     * pass 覆盖；若用全局 static 列表会被其它 encoder 的 submit() 抢消费（此时本 ctx
     * 命令尚未提交 GPU，读回全 0）。submit() 里 dx12Submit 提交 GPU 后执行 dump，
     * deviceWaitIdle 才能读到真实内容。
     */
    private static final java.util.Map<Long, java.util.List<Dx12RenderPassBackend>>
        gPendingAtlasByCtx = new java.util.HashMap<>();

    /** P38 诊断：submit()（共享 encoder = 每帧）后读回 16×16 lightmap，验证内容与朝向。 */
    private static final int MAX_LIGHTMAP_DUMPS = 5;
    private static final int LIGHTMAP_DUMP_INTERVAL = 120;
    private static int dx12DebugLightmapTick = 0;
    private static int dx12DebugLightmapDumps = 0;

    // -----------------------------------------------------------------------
    // P3 帧时间插桩（仅 DX12_PROF=1 时启用，正常游玩零开销）
    // 目的：量化 submit() 内部各同步阶段（RECORDING_READY 握手 / 等提交完成）
    // 与帧间隔的耗时，用于判断多帧飞行 FrameManager 的实际可回收收益。
    // -----------------------------------------------------------------------
    private static final int PROF_INTERVAL = 300;
    private static final long PROF_REPORT_INTERVAL_NS = 2_000_000_000L;
    private static long gProfAsyncFrames = 0;
    private static long gProfLastReportNs = 0;
    private static long gProfLastSubmitNs = 0;
    private static long gProfIntervalNs = 0;
    private static long gProfRecordingReadyNs = 0;
    private static long gProfWaitSubmitNs = 0;
    private static long gProfTotalNs = 0;

    public Dx12CommandEncoderBackend() {
        this(null);
    }

    public Dx12CommandEncoderBackend(@Nullable Dx12Device device) {
        this.device = device;
        this.ctx = Dx12Native.dx12CreateCommandEncoder();
        if (this.ctx == 0) {
            throw new IllegalStateException("dx12CreateCommandEncoder returned a null handle");
        }
        this.transientMemory = new Dx12TransientMemory(this.ctx, this::ensureListOpen);
        // P33 fix：在构造函数中打开命令列表。beginCommandList 现在是幂等的
        // （C++ 侧若 listOpen=1 则跳过 Reset），因此 submit() 可安全再次调用而
        // 不会触发 allocator Reset E_FAIL。这确保了 self-test 等一次性路径的
        // recording 方法（writeToBuffer 等）能在 listOpen=1 的状态下执行。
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

    public boolean dx12HasActiveRenderPass() {
        return this.currentRenderPass != null;
    }

    /** Invalidates cross-pass PSO and IA (VB/IB) caches (called after list reset/submit/end/ExecuteBundle). */
    void invalidatePipelineCache() {
        this.lastPipelineHandle = 0L;
        this.lastUseDepth = false;
        java.util.Arrays.fill(this.lastVbHandles, 0L);
        java.util.Arrays.fill(this.lastVbOffsets, -1L);
        java.util.Arrays.fill(this.lastVbStrides, 0);
        this.lastIbHandle = 0L;
        this.lastIbType = -1;
        this.lastDescValid = false;
    }

    void invalidateDescriptorCache() {
        this.lastDescValid = false;
    }

    boolean matchesLastDescriptors(long pipelineHandle, int count, int[] types, long[] buffers,
        long[] offsets, long[] lengths, int[] texelFormats, long[] views) {
        if (!this.lastDescValid || this.lastDescPipelineHandle != pipelineHandle
            || this.lastDescCount != count) {
            return false;
        }
        final int[] lt = this.lastDescTypes;
        final long[] lb = this.lastDescBuffers;
        final long[] lo = this.lastDescOffsets;
        final long[] ll = this.lastDescLengths;
        final int[] ltf = this.lastDescTexelFormats;
        final long[] lv = this.lastDescViews;
        for (int i = 0; i < count; i++) {
            if (lt[i] != types[i] || lb[i] != buffers[i] || lo[i] != offsets[i]
                || ll[i] != lengths[i] || ltf[i] != texelFormats[i] || lv[i] != views[i]) {
                return false;
            }
        }
        return true;
    }

    void recordLastDescriptors(long pipelineHandle, int count, int[] types, long[] buffers,
        long[] offsets, long[] lengths, int[] texelFormats, long[] views, long[] viewTexHandles) {
        if (this.lastDescTypes.length < count) {
            this.lastDescTypes = new int[count];
            this.lastDescBuffers = new long[count];
            this.lastDescOffsets = new long[count];
            this.lastDescLengths = new long[count];
            this.lastDescTexelFormats = new int[count];
            this.lastDescViews = new long[count];
            this.lastDescViewTexHandles = new long[count];
        }
        System.arraycopy(types, 0, this.lastDescTypes, 0, count);
        System.arraycopy(buffers, 0, this.lastDescBuffers, 0, count);
        System.arraycopy(offsets, 0, this.lastDescOffsets, 0, count);
        System.arraycopy(lengths, 0, this.lastDescLengths, 0, count);
        System.arraycopy(texelFormats, 0, this.lastDescTexelFormats, 0, count);
        System.arraycopy(views, 0, this.lastDescViews, 0, count);
        System.arraycopy(viewTexHandles, 0, this.lastDescViewTexHandles, 0, count);
        this.lastDescPipelineHandle = pipelineHandle;
        this.lastDescCount = count;
        this.lastDescValid = true;
    }

    private void invalidateDescIfTextureUsed(long texHandle) {
        if (!this.lastDescValid || texHandle == 0L) {
            return;
        }
        final int count = this.lastDescCount;
        final long[] texHandles = this.lastDescViewTexHandles;
        for (int i = 0; i < count; i++) {
            if (texHandles[i] == texHandle) {
                this.lastDescValid = false;
                return;
            }
        }
    }

    private void invalidateDescIfBufferUsed(long bufHandle) {
        if (!this.lastDescValid || bufHandle == 0L) {
            return;
        }
        final int count = this.lastDescCount;
        final long[] bufHandles = this.lastDescBuffers;
        for (int i = 0; i < count; i++) {
            if (bufHandles[i] == bufHandle) {
                this.lastDescValid = false;
                return;
            }
        }
    }

    private void recordPendingColorClear(GpuTexture texture, Vector4fc clearColor) {
        long handle = textureHandle(texture);
        int count = this.pendingColorClearCount;
        for (int i = 0; i < count; i++) {
            if (this.pendingColorClearHandles[i] == handle) {
                int base = i * 4;
                this.pendingColorClearRGBA[base] = clearColor.x();
                this.pendingColorClearRGBA[base + 1] = clearColor.y();
                this.pendingColorClearRGBA[base + 2] = clearColor.z();
                this.pendingColorClearRGBA[base + 3] = clearColor.w();
                this.pendingColorClearWidths[i] = texture.getWidth(0);
                this.pendingColorClearHeights[i] = texture.getHeight(0);
                return;
            }
        }
        if (count == MAX_PENDING_COLOR_CLEARS) {
            this.flushPendingClears();
            count = 0;
        }
        int base = count * 4;
        this.pendingColorClearHandles[count] = handle;
        this.pendingColorClearWidths[count] = texture.getWidth(0);
        this.pendingColorClearHeights[count] = texture.getHeight(0);
        this.pendingColorClearRGBA[base] = clearColor.x();
        this.pendingColorClearRGBA[base + 1] = clearColor.y();
        this.pendingColorClearRGBA[base + 2] = clearColor.z();
        this.pendingColorClearRGBA[base + 3] = clearColor.w();
        this.pendingColorClearCount = count + 1;
    }

    private void recordPendingDepthClear(GpuTexture texture, double clearDepth) {
        long handle = textureHandle(texture);
        if (this.pendingDepthClearHandle != 0L && this.pendingDepthClearHandle != handle) {
            Dx12StickyPass.flushIfOpen(this);
            this.ensureListOpen();
            this.invalidateDescIfTextureUsed(this.pendingDepthClearHandle);
            Dx12Native.dx12ClearDepthTexture(this.ctx, this.pendingDepthClearHandle,
                this.pendingDepthClearValue);
        }
        this.pendingDepthClearHandle = handle;
        this.pendingDepthClearWidth = texture.getWidth(0);
        this.pendingDepthClearHeight = texture.getHeight(0);
        this.pendingDepthClearValue = clearDepth;
    }

    private void removePendingColorClearAt(int idx) {
        int last = this.pendingColorClearCount - 1;
        if (idx < last) {
            this.pendingColorClearHandles[idx] = this.pendingColorClearHandles[last];
            this.pendingColorClearWidths[idx] = this.pendingColorClearWidths[last];
            this.pendingColorClearHeights[idx] = this.pendingColorClearHeights[last];
            int dstBase = idx * 4;
            int srcBase = last * 4;
            this.pendingColorClearRGBA[dstBase] = this.pendingColorClearRGBA[srcBase];
            this.pendingColorClearRGBA[dstBase + 1] = this.pendingColorClearRGBA[srcBase + 1];
            this.pendingColorClearRGBA[dstBase + 2] = this.pendingColorClearRGBA[srcBase + 2];
            this.pendingColorClearRGBA[dstBase + 3] = this.pendingColorClearRGBA[srcBase + 3];
        }
        this.pendingColorClearCount = last;
    }

    private void flushPendingClears() {
        int count = this.pendingColorClearCount;
        long depthHandle = this.pendingDepthClearHandle;
        if (count == 0 && depthHandle == 0L) {
            return;
        }
        Dx12StickyPass.flushIfOpen(this);
        this.ensureListOpen();
        for (int i = 0; i < count; i++) {
            long ch = this.pendingColorClearHandles[i];
            this.invalidateDescIfTextureUsed(ch);
            int base = i * 4;
            Dx12Native.dx12ClearColorTexture(this.ctx, ch,
                this.pendingColorClearRGBA[base],
                this.pendingColorClearRGBA[base + 1],
                this.pendingColorClearRGBA[base + 2],
                this.pendingColorClearRGBA[base + 3]);
        }
        this.pendingColorClearCount = 0;
        if (depthHandle != 0L) {
            this.pendingDepthClearHandle = 0L;
            this.invalidateDescIfTextureUsed(depthHandle);
            Dx12Native.dx12ClearDepthTexture(this.ctx, depthHandle, this.pendingDepthClearValue);
        }
    }

    boolean hasAnyPendingClears() {
        return this.pendingColorClearCount != 0 || this.pendingDepthClearHandle != 0L;
    }

    void consumePendingClearsForStickyPass(
            long color,
            long depth,
            byte[] outColorClearFlag,
            float[] outColorClearRgba,
            byte[] outDepthClearFlag,
            double[] outDepthClearValue) {
        outColorClearFlag[0] = 0;
        outDepthClearFlag[0] = 0;
        int count = this.pendingColorClearCount;
        long depthHandle = this.pendingDepthClearHandle;
        if (count == 0 && depthHandle == 0L) {
            return;
        }
        for (int i = 0; i < count; i++) {
            if (this.pendingColorClearHandles[i] == color) {
                int base = i * 4;
                outColorClearRgba[0] = this.pendingColorClearRGBA[base];
                outColorClearRgba[1] = this.pendingColorClearRGBA[base + 1];
                outColorClearRgba[2] = this.pendingColorClearRGBA[base + 2];
                outColorClearRgba[3] = this.pendingColorClearRGBA[base + 3];
                outColorClearFlag[0] = 1;
                this.removePendingColorClearAt(i);
                break;
            }
        }
        if (depth != 0L && this.pendingDepthClearHandle == depth) {
            outDepthClearValue[0] = this.pendingDepthClearValue;
            outDepthClearFlag[0] = 1;
            this.pendingDepthClearHandle = 0L;
        }
        if (this.pendingColorClearCount > 0 || this.pendingDepthClearHandle != 0L) {
            this.flushPendingClears();
        }
    }

    /**
     * P33：懒加载打开命令列表。dx12BeginCommandList 是幂等的（C++ 侧若 listOpen=1
     * 则跳过 Reset），因此重复调用安全；列表未打开时会执行 allocator reset（内部按
     * fenceValue-2 等待 GPU 释放该 allocator）并 Reset 命令列表，随后录制命令。
     */
    private void ensureListOpen() {
        // P61：结算上一帧挂起的提交。必须在读取 listOpen **之前**完成——渲染线程
        // 的 submitCommandList 会 Close 旧列表（listOpen 1→0），若先读 listOpen
        // 可能读到它尚未 Close 的中间态而跳过 begin，主线程随即写进一条正在被
        // 渲染线程关闭/提交的列表（数据竞争）。
        settlePendingSubmit();
        this.verifyAndReopenListIfNeeded();
    }

    /**
     * Ensures the native command list is open, checking {@code dx12IsListOpen} whenever
     * {@link #listOpen} is false or {@link #needsNativeListCheck} was set by an error/timeout path.
     *
     * @return {@code true} if the native command list had to be reopened.
     */
    boolean ensureListOpenReopened() {
        settlePendingSubmit();
        return this.verifyAndReopenListIfNeeded();
    }

    private boolean verifyAndReopenListIfNeeded() {
        if (this.listOpen && !this.needsNativeListCheck) {
            return false;
        }
        boolean nativeOpen = Dx12Native.dx12IsListOpen(this.ctx);
        this.needsNativeListCheck = false;
        if (nativeOpen) {
            this.listOpen = true;
            return false;
        }
        // P33 fix：ASYNC 路径下 begin/Reset 由主线程负责（渲染线程不再触碰
        // allocator/list），因此这里直接打开即可，不存在与渲染线程竞争的问题。
        this.listOpen = false;
        Dx12StickyPass.resetIfCtx(this.ctx);
        Dx12RenderProf.begin(Dx12RenderProf.BEGIN_CMD);
        Dx12Native.dx12BeginCommandList(this.ctx);
        Dx12RenderProf.end(Dx12RenderProf.BEGIN_CMD);
        this.listOpen = true;
        this.invalidatePipelineCache();
        return true;
    }

    /**
     * P61：结算上一帧挂起的异步提交（{@link #pendingSubmit}）。
     *
     * <p>调用点必须早于下一帧的 dx12BeginCommandList：beginCommandList 会读写
     * ctx 的 fenceValue / currentListSlot / commandList / resourceState，这些状态
     * 同时被渲染线程的 submitCommandList（Close + ExecuteCommandLists + Signal）
     * 修改，未结算就 Reset 会产生数据竞争。
     */
    public void settlePendingSubmit() {
        if (!this.pendingSubmit) {
            return;
        }
        this.pendingSubmit = false;
        final boolean prof = Dx12Native.PROF;
        final boolean trace = prof || Dx12RenderProf.SPIKE_TRACE;
        long t0 = trace ? System.nanoTime() : 0L;
        boolean completed = Dx12Native.dx12AsyncRenderWaitComplete(this.ctx, 10_000L);
        if (trace) {
            long dt = System.nanoTime() - t0;
            if (prof) gProfWaitSubmitNs += dt;
            if (Dx12RenderProf.SPIKE_TRACE) Dx12RenderProf.lastWaitSubmitNs += dt;
        }
        if (!completed) {
            this.needsNativeListCheck = true;
            this.invalidatePipelineCache();
            System.err.println("[dx12] [P33] asyncRenderWaitComplete timeout! ctx=0x"
                + Long.toHexString(this.ctx));
            System.err.flush();
            return;
        }
        if (!this.pendingCallbacks.isEmpty()) {
            this.assignSubmittedCallbackFences(Dx12Native.dx12GetFenceValue(this.ctx));
        }
    }

    /**
     * 纯判定函数：仅当回调已被赋予有效提交 fence 且 GPU 已完成该 fence 时允许执行。
     */
    static boolean canRunCallback(long targetFence, long completedFence) {
        return targetFence > 0L && completedFence >= targetFence;
    }

    /**
     * 将当前队列中所有尚未标记提交的回调标记为已提交；若同步 submit 已返回确切
     * queue fence 值（{@code > 0L}），一并绑定。异步 submit 传 {@code 0L}，等
     * {@link #settlePendingSubmit()} 完成握手后再补绑真实 fence 值。
     */
    private void markPendingCallbacksSubmitted(long submittedFence) {
        if (this.pendingCallbacks.isEmpty()) {
            return;
        }
        for (int i = 0, n = this.pendingCallbacks.size(); i < n; i++) {
            PendingCallback entry = this.pendingCallbacks.get(i);
            if (!entry.submitted) {
                entry.submitted = true;
                if (submittedFence > 0L) {
                    entry.targetQueueFence = submittedFence;
                }
            }
        }
    }

    /**
     * 在异步提交握手完成后，为所有已提交但尚未绑定 fence 值的回调补绑本次提交
     * signal 的确切 queue fence 值。
     */
    private void assignSubmittedCallbackFences(long submittedFence) {
        if (submittedFence <= 0L) {
            return;
        }
        for (int i = 0, n = this.pendingCallbacks.size(); i < n; i++) {
            PendingCallback entry = this.pendingCallbacks.get(i);
            if (entry.submitted && entry.targetQueueFence == 0L) {
                entry.targetQueueFence = submittedFence;
            }
        }
    }

    /**
     * 非阻塞轮询并执行「拷贝所在的命令列表已经提交、并且 GPU fence 已完成」的读回回调。
     *
     * <p>必须在每帧开头、F2 之类的回调入队**之前**调用（挂在 {@code Minecraft.runTick}
     * 的 HEAD）。使用 {@code dx12WaitForFence(ctx, targetFence, 0L)} 零超时纯轮询，
     * 绝不阻塞渲染线程或触发 {@code settlePendingSubmit()}。按 FIFO 顺序消费。
     */
    public void flushDeferredCallbacks() {
        if (this.pendingCallbacks.isEmpty()) {
            return;
        }
        int runCount = 0;
        for (int i = 0, n = this.pendingCallbacks.size(); i < n; i++) {
            PendingCallback entry = this.pendingCallbacks.get(i);
            if (!entry.submitted || entry.targetQueueFence <= 0L) {
                // 尚未提交，或异步提交尚未 settle 得到确切 fence → 保留 FIFO 顺序，下帧再查。
                break;
            }
            boolean ready = false;
            try {
                // timeoutNs = 0L: native 快路径仅比对 GetCompletedValue() >= value，绝不阻塞/创建事件。
                ready = Dx12Native.dx12WaitForFence(this.ctx, entry.targetQueueFence, 0L);
            } catch (Throwable ignored) {
                break;
            }
            if (!ready) {
                break;
            }
            runCount++;
        }
        if (runCount == 0) {
            return;
        }
        for (int i = 0; i < runCount; i++) {
            PendingCallback entry = this.pendingCallbacks.remove(0);
            try {
                entry.runnable.run();
            } catch (Throwable t) {
                System.err.println("[dx12-java] deferred readback callback failed: " + t);
                t.printStackTrace();
            }
        }
    }

    /**
     * 关闭阶段尽力清空已提交的读回回调，防止截图等读回任务在 teardown 时泄漏。
     */
    private void drainDeferredCallbacksOnClose() {
        if (this.pendingCallbacks.isEmpty()) {
            return;
        }
        while (!this.pendingCallbacks.isEmpty()) {
            PendingCallback entry = this.pendingCallbacks.get(0);
            if (!entry.submitted || entry.targetQueueFence <= 0L) {
                break;
            }
            try {
                Dx12Native.dx12WaitForFence(this.ctx, entry.targetQueueFence, 5_000_000_000L);
            } catch (Throwable ignored) {
            }
            this.pendingCallbacks.remove(0);
            try {
                entry.runnable.run();
            } catch (Throwable t) {
                System.err.println("[dx12-java] deferred readback callback failed on close: " + t);
                t.printStackTrace();
            }
        }
    }

    private static long textureHandle(GpuTexture texture) {
        return ((Dx12GpuTexture) texture).handle();
    }

    private static long bufferHandle(GpuBuffer buffer) {
        return ((Dx12GpuBuffer) buffer).handle();
    }

    /** P3 插桩：纳秒 -> 毫秒，保留两位小数。 */
    private static double profMs(double ns) {
        return Math.round(ns * 1e-6 * 100.0) / 100.0;
    }

    // -----------------------------------------------------------------------
    // Transient memory
    // -----------------------------------------------------------------------

    @Override
    public TransientMemory transientMemory() {
        return this.transientMemory;
    }

    // -----------------------------------------------------------------------
    // Render pass
    // -----------------------------------------------------------------------

    @Override
    public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
        List<RenderPassDescriptor.@Nullable Attachment<Optional<Vector4fc>>> colorAttachments =
            descriptor.colorAttachments();
        int colorCount = colorAttachments.size();
        long[] colorTextures;
        int[] colorMips;
        byte[] colorClearFlags;
        float[] clearColors;
        if (colorCount == 0) {
            colorTextures = EMPTY_LONGS;
            colorMips = EMPTY_INTS;
            colorClearFlags = EMPTY_BYTES;
            clearColors = EMPTY_FLOATS;
        } else if (colorCount <= CACHED_COLOR_SLOTS) {
            int slot = colorCount - 1;
            if (this.scratchColorTextures[slot] == null) {
                this.scratchColorTextures[slot] = new long[colorCount];
                this.scratchColorMips[slot] = new int[colorCount];
                this.scratchColorClearFlags[slot] = new byte[colorCount];
                this.scratchClearColors[slot] = new float[colorCount * 4];
            }
            colorTextures = this.scratchColorTextures[slot];
            colorMips = this.scratchColorMips[slot];
            colorClearFlags = this.scratchColorClearFlags[slot];
            clearColors = this.scratchClearColors[slot];
        } else {
            colorTextures = new long[colorCount];
            colorMips = new int[colorCount];
            colorClearFlags = new byte[colorCount];
            clearColors = new float[colorCount * 4];
        }
        for (int i = 0; i < colorCount; ++i) {
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> attachment = colorAttachments.get(i);
            if (attachment == null) {
                colorTextures[i] = 0L;  // withUnusedColorAttachment
                colorMips[i] = 0;
                colorClearFlags[i] = 0;
                continue;
            }
            GpuTextureView view = attachment.textureView();
            colorTextures[i] = ((Dx12GpuTexture) view.texture()).handle();
            // P3b：把 view 的 base mip 传给 native RTV（TextureAtlas 对 mipViews[level]
            // 逐级上传；此前 RTV 恒绑 mip0 → 图集 mip1+ 从未写入，远处大 LOD 采样
            // 到未初始化内容）。
            colorMips[i] = (view instanceof Dx12GpuTextureView dx12View) ? dx12View.baseMip() : 0;
            if (attachment.clearValue().isPresent()) {
                Vector4fc color = attachment.clearValue().get();
                colorClearFlags[i] = 1;
                clearColors[i * 4] = color.x();
                clearColors[i * 4 + 1] = color.y();
                clearColors[i * 4 + 2] = color.z();
                clearColors[i * 4 + 3] = color.w();
            } else {
                colorClearFlags[i] = 0;
            }
        }

        long depthTexture = 0L;
        int depthMip = 0;
        byte depthClearFlag = 0;
        double depthClearValue = 0.0;
        RenderPassDescriptor.Attachment<OptionalDouble> depthAttachment = descriptor.depthAttachment();
        if (depthAttachment != null) {
            GpuTextureView depthView = depthAttachment.textureView();
            depthTexture = ((Dx12GpuTexture) depthView.texture()).handle();
            if (depthView instanceof Dx12GpuTextureView dx12View) {
                depthMip = dx12View.baseMip();
            }
            if (depthAttachment.clearValue().isPresent()) {
                depthClearFlag = 1;
                depthClearValue = depthAttachment.clearValue().getAsDouble();
            }
        }

        RenderPass.RenderArea area = descriptor.renderArea;
        int x = 0, y = 0, w = 0, h = 0;
        if (area != null) {
            x = area.x();
            y = area.y();
            w = area.width();
            h = area.height();
        } else {
            // Fall back to the first attachment's size (vanilla asserts non-null).
            if (colorCount > 0) {
                GpuTextureView view = colorAttachments.get(0).textureView();
                w = view.getWidth(0);
                h = view.getHeight(0);
            }
        }

        // P33：确保命令列表已打开
        Dx12StickyPass.flushIfOpen(this);
        this.ensureListOpen();
        // Fold pending full-texture clears into dx12BeginRenderPass when possible.
        if (this.pendingColorClearCount > 0) {
            for (int i = 0; i < colorCount; ++i) {
                long ch = colorTextures[i];
                if (ch == 0L) {
                    continue;
                }
                for (int p = 0; p < this.pendingColorClearCount; ++p) {
                    if (this.pendingColorClearHandles[p] == ch) {
                        boolean coversFull = colorMips[i] == 0
                            && (area == null
                                || (x == 0 && y == 0
                                    && w >= this.pendingColorClearWidths[p]
                                    && h >= this.pendingColorClearHeights[p]));
                        int base = p * 4;
                        if (coversFull) {
                            if (colorClearFlags[i] == 0) {
                                colorClearFlags[i] = 1;
                                clearColors[i * 4] = this.pendingColorClearRGBA[base];
                                clearColors[i * 4 + 1] = this.pendingColorClearRGBA[base + 1];
                                clearColors[i * 4 + 2] = this.pendingColorClearRGBA[base + 2];
                                clearColors[i * 4 + 3] = this.pendingColorClearRGBA[base + 3];
                            }
                        } else {
                            Dx12Native.dx12ClearColorTexture(this.ctx, ch,
                                this.pendingColorClearRGBA[base],
                                this.pendingColorClearRGBA[base + 1],
                                this.pendingColorClearRGBA[base + 2],
                                this.pendingColorClearRGBA[base + 3]);
                        }
                        this.removePendingColorClearAt(p);
                        break;
                    }
                }
            }
        }
        if (this.pendingDepthClearHandle != 0L && depthTexture == this.pendingDepthClearHandle) {
            boolean coversFull = depthMip == 0
                && (area == null
                    || (x == 0 && y == 0
                        && w >= this.pendingDepthClearWidth
                        && h >= this.pendingDepthClearHeight));
            if (coversFull) {
                if (depthClearFlag == 0) {
                    depthClearFlag = 1;
                    depthClearValue = this.pendingDepthClearValue;
                }
            } else {
                Dx12Native.dx12ClearDepthTexture(this.ctx, this.pendingDepthClearHandle,
                    this.pendingDepthClearValue);
            }
            this.pendingDepthClearHandle = 0L;
        }
        if (this.lastDescValid) {
            for (int i = 0; i < colorCount && this.lastDescValid; ++i) {
                this.invalidateDescIfTextureUsed(colorTextures[i]);
            }
            this.invalidateDescIfTextureUsed(depthTexture);
        }
        if (!this.listOpen || this.needsNativeListCheck) {
            this.verifyAndReopenListIfNeeded();
        }
        Dx12Native.dx12BeginRenderPass(this.ctx, colorTextures, colorMips,
            colorClearFlags, clearColors, depthTexture, depthMip,
            depthClearFlag, depthClearValue, x, y, w, h);
        boolean hasDepth = depthTexture != 0L;
        // P28/P31：识别「离屏图集合成 pass」（GuiItemAtlas / PictureInPicture），其特征是
        // color[0] 的 usage == 13 = COPY_DST|TEXTURE_BINDING|RENDER_ATTACHMENT（GpuTexture 位常量
        // 1|4|8）且带 depth attachment（color depth usage==9，lightmap 则无 depth）。
        // 这类 pass 用 invertY=true 的正交投影渲染，其内容随后以 GL 自底向上的 UV 约定采样，
        // 在 D3D12（NDC Y 向上）下需要 flipY 变体管线（shader 注入 gl_Position.y 取反）修正。
        //
        // 注意：绝不能用 usage == 15（=COPY_DST|COPY_SRC|TEXTURE_BINDING|RENDER_ATTACHMENT，主窗口
        // MainTarget / TextureAtlas 的通用特征）。此前误用 15 导致每帧主窗口 pass 被判定为
        // 「离屏图集 pass」，对 item_cutout/entity_cutout 注入 Y 翻转并翻转 scissor，使 GUI 图标
        // 镜像/错位、按钮底图裁剪区错乱（实测日志中 854x480 主 pass 命中 4920 次）。
        boolean flipY = false;
        if (hasDepth && colorCount > 0) {
            RenderPassDescriptor.Attachment<Optional<Vector4fc>> first = colorAttachments.get(0);
            if (first != null && first.textureView() != null) {
                int usage = ((Dx12GpuTexture) first.textureView().texture()).usage();
                if (usage == 13) {
                    flipY = true;
                    // 每个离屏 pass 都会命中（实测单次启动 6 万+ 次），必须走 verbose 门控。
                    if (Dx12Native.LOG_VERBOSE) {
                        System.err.println("[dx12-java] [P28] flipY=true for offscreen GUI atlas/PIP pass ("
                            + w + "x" + h + ")");
                        System.err.flush();
                    }
                }
            }
        }
        // P6 诊断：打印 pass 尺寸 + Java 调用来源（P29：getStackTrace() 开销大，
        // 仅 DX12_LOG_VERBOSE=1 时输出，避免图集上传时每帧数百次堆栈遍历）。
        if (Dx12Native.LOG_VERBOSE) {
            StackTraceElement[] st = Thread.currentThread().getStackTrace();
            StringBuilder sb = new StringBuilder();
            sb.append("createRenderPass: ").append(w).append('x').append(h)
                .append(" area=").append(x).append(',').append(y)
                .append(hasDepth ? " depth=yes" : " depth=no").append(" from:");
            int shown = 0;
            for (int i = 3; i < st.length && shown < 6; ++i) {
                String cn = st[i].getClassName();
                int dot = cn.lastIndexOf('.');
                sb.append(' ').append(dot >= 0 ? cn.substring(dot + 1) : cn)
                    .append('.').append(st[i].getMethodName());
                shown++;
            }
            System.err.println("[dx12-java] " + sb);
            System.err.flush();
        }
        long primaryColorTex = colorCount > 0 ? colorTextures[0] : 0L;
        // outputWidth/outputHeight 是渲染目标纹理的完整尺寸（不是 RenderArea 子区域），
        // 供 flipY/disableScissor 等换算坐标使用；RenderArea 单独保存在 area 字段。
        int targetW = w, targetH = h;
        if (colorCount > 0 && colorAttachments.get(0) != null
            && colorAttachments.get(0).textureView() != null) {
            GpuTextureView targetView = colorAttachments.get(0).textureView();
            targetW = targetView.getWidth(0);
            targetH = targetView.getHeight(0);
        } else if (depthAttachment != null && depthAttachment.textureView() != null) {
            GpuTextureView targetView = depthAttachment.textureView();
            targetW = targetView.getWidth(0);
            targetH = targetView.getHeight(0);
        }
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
    public void submitRenderPass() {
        Dx12RenderPassBackend pass = this.currentRenderPass;
        Dx12Native.dx12EndRenderPass(this.ctx);
        this.currentRenderPass = null;
        if (pass != null && pass == this.reusableRenderPass) {
            pass.clearPassRefs();
            this.reusablePassInUse = false;
        }
        // P27 诊断：animate_sprite_blit / interpolate 图集合成 pass 结束 → 记录待 dump 的 pass。
        // 注意：dx12EndRenderPass 只在命令列表上记录 draw，GPU 要等 submit() 的
        // dx12Submit 才真正执行。因此 dump 必须推迟到 submit() 之后执行，否则
        // dbgReadbackTexturePixels 的 deviceWaitIdle 等待不到未提交的命令，读回全 0。
        // P29：dump 含 deviceWaitIdle，整条 P27 链路仅在 DX12_LOG_VERBOSE=1 时启用。
        if (Dx12Native.LOG_VERBOSE && pass != null && gDumpedAtlas.size() < MAX_ATLAS_DUMPS) {
            String loc = pass.pipelineLocation();
            if (loc != null && (loc.contains("animate") || loc.contains("sprite"))) {
                gPendingAtlasByCtx.computeIfAbsent(this.ctx, k -> new ArrayList<>()).add(pass);
                System.err.println("[dx12-java] P27 pending atlas dump ctx=0x"
                    + Long.toHexString(this.ctx)
                    + " pass=" + loc + " colorTex=0x" + Long.toHexString(pass.colorTargetHandle())
                    + " area=" + pass.areaX() + "," + pass.areaY()
                    + " " + pass.areaWidth() + "x" + pass.areaHeight());
                System.err.flush();
            }
        }
    }

    // -----------------------------------------------------------------------
    // Clears
    // -----------------------------------------------------------------------

    @Override
    public void clearColorTexture(GpuTexture colorTexture, Vector4fc clearColor) {
        this.recordPendingColorClear(colorTexture, clearColor);
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor,
        GpuTexture depthTexture, double clearDepth) {
        this.recordPendingColorClear(colorTexture, clearColor);
        this.recordPendingDepthClear(depthTexture, clearDepth);
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture colorTexture, Vector4fc clearColor,
        GpuTexture depthTexture, double clearDepth, int regionX, int regionY,
        int regionWidth, int regionHeight) {
        // P33：确保命令列表已打开
        Dx12StickyPass.flushIfOpen(this);
        this.flushPendingClears();
        this.ensureListOpen();
        // P3b fix：GuiItemAtlas 槽位 STALE 重绘前只清该槽位矩形区域。原实现忽略
        // region 整图清空 → 滚动/翻页触发任意槽位重绘时把整张物品图集抹掉，其它
        // 已烘好的槽位图标（图集区域仍标记有效、不再触发重绘）随之消失。
        long colorTexHandle = textureHandle(colorTexture);
        long depthTexHandle = textureHandle(depthTexture);
        this.invalidateDescIfTextureUsed(colorTexHandle);
        this.invalidateDescIfTextureUsed(depthTexHandle);
        Dx12Native.dx12ClearColorTextureRegion(this.ctx, colorTexHandle,
            clearColor.x(), clearColor.y(), clearColor.z(), clearColor.w(),
            regionX, regionY, regionWidth, regionHeight);
        Dx12Native.dx12ClearDepthTextureRegion(this.ctx, depthTexHandle,
            clearDepth, regionX, regionY, regionWidth, regionHeight);
    }

    @Override
    public void clearDepthTexture(GpuTexture depthTexture, double clearDepth) {
        this.recordPendingDepthClear(depthTexture, clearDepth);
    }

    // -----------------------------------------------------------------------
    // Copies
    // -----------------------------------------------------------------------

    @Override
    public void writeToBuffer(GpuBufferSlice destination, ByteBuffer data) {
        int len = data.remaining();
        if (len == 0) {
            return;
        }
        GpuBuffer dst = destination.buffer();
        // Keep writeToBuffer timeline-ordered via transient staging + GPU copy
        // (matching VulkanCommandEncoder.writeToBuffer). Writing directly to a
        // persistently-mapped USAGE_MAP_WRITE buffer races with already-recorded
        // GPU reads in the open command list / in-flight frames.
        // P33：确保命令列表已打开
        Dx12StickyPass.flushIfOpen(this);
        this.ensureListOpen();
        // 与官方 VulkanCommandEncoder.writeToBuffer 对齐：直接上传，不做 NaN 检测/替换。
        // 若数据含 NaN（例如投影矩阵 near/far 异常），应在源头修复，而非在上传时暴力覆盖。
        // 暴力替换会把整块顶点数据也错误地覆写，导致黑屏（P7 根因定位）。
        GpuBufferSlice staging = this.transientMemory.uploadBufferStaging(data);
        long dstHandle = bufferHandle(dst);
        this.invalidateDescIfBufferUsed(dstHandle);
        Dx12Native.dx12CopyBuffer(this.ctx, bufferHandle(staging.buffer()), staging.offset(),
            dstHandle, destination.offset(), len);
    }

    @Override
    public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice target) {
        long len = source.length();
        if (len <= 0L) {
            return;
        }
        long srcHandle = bufferHandle(source.buffer());
        long dstHandle = bufferHandle(target.buffer());
        if (srcHandle == dstHandle && source.offset() == target.offset()) {
            return;
        }
        // P33：确保命令列表已打开
        Dx12StickyPass.flushIfOpen(this);
        this.ensureListOpen();
        // P22 诊断：记录 copyToBuffer 参数，排查缓冲区大小不足（P29：仅 verbose）。
        // 注意：copyToBuffer 由图集/区块/实体的 StagingBuffer 上传路径每帧调用数十次，
        // 且 System.err.printf 会绕过 log4j 直写控制台，无条件打印会造成每帧同步 I/O
        // （P53 采样中表现为 writeBytes 热点）——必须门控。
        if (Dx12Native.LOG_VERBOSE) {
            System.err.printf("[dx12-java] copyToBuf srcBuf=%x srcOff=%d srcLen=%d dstBuf=%x dstOff=%d%n",
                srcHandle, (int)source.offset(), (int)len,
                dstHandle, (int)target.offset());
            System.err.flush();
        }
        this.invalidateDescIfBufferUsed(srcHandle);
        this.invalidateDescIfBufferUsed(dstHandle);
        Dx12Native.dx12CopyBuffer(this.ctx, srcHandle, source.offset(),
            dstHandle, target.offset(), len);
    }

    @Override
    public void writeToTexture(GpuTexture destination, ByteBuffer source, int mipLevel,
        int depthOrLayer, int destX, int destY, int width, int height) {
        // P33：确保命令列表已打开
        Dx12StickyPass.flushIfOpen(this);
        this.flushPendingClears();
        this.ensureListOpen();
        GpuBufferSlice staging = this.transientMemory.uploadStaging(source, 512,
            GpuBuffer.USAGE_COPY_SRC);
        long dstTexHandle = textureHandle(destination);
        this.invalidateDescIfTextureUsed(dstTexHandle);
        Dx12Native.dx12WriteToTexture(this.ctx, bufferHandle(staging.buffer()), staging.offset(),
            width, height, dstTexHandle, mipLevel, depthOrLayer, destX, destY);
    }

    @Override
    public void copyBufferToTexture(GpuBufferSlice source, int sourceX, int sourceY,
        int sourceWidth, int sourceHeight, GpuTexture destination, int destinationX,
        int destinationY, int copyWidth, int copyHeight, int mipLevel, int arrayLayer) {
        // P54 fix：必须显式确保命令列表已打开。此前该路径依赖 uploadStaging 内部的
        // staging->DEFAULT 拷贝顺带调用 ensureListOpen；P54 将 uploadStaging 改为纯
        // CPU 侧的块内映射写入（不再录制任何 GPU 命令）后，这里就会在帧外资源重载
        // （SpriteContents mip 上传 / 图集动画）时抛
        // "dx12CopyBufferToTexture: no open command list" → 图集/字体纹理上传失败
        // → 白屏 + 五颜六色闪烁。
        Dx12StickyPass.flushIfOpen(this);
        this.flushPendingClears();
        this.ensureListOpen();
        int texelSize = destination.getFormat().blockSize();
        long skipTexels = (long) sourceX + (long) sourceY * sourceWidth;
        long skipBytes = skipTexels * texelSize;
        long srcBufHandle = bufferHandle(source.buffer());
        long dstTexHandle = textureHandle(destination);
        this.invalidateDescIfBufferUsed(srcBufHandle);
        this.invalidateDescIfTextureUsed(dstTexHandle);
        Dx12Native.dx12CopyBufferToTexture(this.ctx, srcBufHandle,
            source.offset() + skipBytes, sourceWidth, sourceHeight,
            dstTexHandle, mipLevel, arrayLayer,
            destinationX, destinationY, copyWidth, copyHeight);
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
        // P33：确保命令列表已打开
        Dx12StickyPass.flushIfOpen(this);
        this.flushPendingClears();
        this.ensureListOpen();
        long srcTexHandle = textureHandle(source);
        long dstBufHandle = bufferHandle(destination);
        this.invalidateDescIfTextureUsed(srcTexHandle);
        this.invalidateDescIfBufferUsed(dstBufHandle);
        Dx12Native.dx12CopyTextureToBuffer(this.ctx, srcTexHandle, mipLevel, 0,
            x, y, width, height, dstBufHandle, offset);
        // 延迟到「下一帧开头、且拷贝所在的列表已经 submit 之后」再执行。
        // 见 {@link #flushDeferredCallbacks()}。
        if (callback == null) {
            return;
        }
        // D3D12 的 CopyTextureRegion 输出是「自顶向下」的行序（第 0 行 = 屏幕顶部），
        // 而 MC 的截图代码沿用 GL 习惯会再翻一次 Y（setPixelABGR(..., height-y-1, ...)），
        // 结果截图上下颠倒。这里在回调前把读回缓冲的行序翻成自底向上，抵消那次翻转。
        int blockSize = source.getFormat().blockSize();
        Runnable deferred = () -> {
            flipReadbackRows(destination, offset, width, height, blockSize);
            callback.run();
        };
        this.pendingCallbacks.add(new PendingCallback(deferred));
    }

    /**
     * 把 READBACK buffer 里的图像按行首尾对调（top-down → bottom-up）。
     *
     * <p>只在读回回调执行前调用：此时 GPU 拷贝已完成、fence 也已等过，映射是安全的。
     * 行距是紧凑的 {@code width * blockSize}（native 的 copyTextureToBuffer 就是这么拷的）。
     */
    private static void flipReadbackRows(GpuBuffer buffer, long offset,
                                         int width, int height, int blockSize) {
        if (width <= 0 || height <= 1 || blockSize <= 0) {
            return;
        }
        long rowBytes = (long) width * blockSize;
        long total = rowBytes * height;
        if (rowBytes <= 0 || total <= 0 || total > Integer.MAX_VALUE) {
            return;
        }
        try (GpuBufferSlice.MappedView view = buffer.map(offset, total, true, false)) {
            ByteBuffer data = view.data();
            int row = (int) rowBytes;
            byte[] first = new byte[row];
            byte[] last = new byte[row];
            for (int top = 0, bottom = height - 1; top < bottom; top++, bottom--) {
                data.position(top * row);
                data.get(first, 0, row);
                data.position(bottom * row);
                data.get(last, 0, row);
                data.position(top * row);
                data.put(last, 0, row);
                data.position(bottom * row);
                data.put(first, 0, row);
            }
        } catch (Throwable t) {
            System.err.println("[dx12-java] screenshot row flip failed: " + t);
        }
    }

    @Override
    public void copyTextureToTexture(GpuTexture source, GpuTexture destination, int mipLevel,
        int destX, int destY, int sourceX, int sourceY, int width, int height) {
        // P33：确保命令列表已打开
        Dx12StickyPass.flushIfOpen(this);
        this.flushPendingClears();
        this.ensureListOpen();
        long srcTexHandle = textureHandle(source);
        long dstTexHandle = textureHandle(destination);
        this.invalidateDescIfTextureUsed(srcTexHandle);
        this.invalidateDescIfTextureUsed(dstTexHandle);
        Dx12Native.dx12CopyTextureToTexture(this.ctx, srcTexHandle,
            dstTexHandle, mipLevel, 0, sourceX, sourceY, destX, destY, width, height);
    }

    // -----------------------------------------------------------------------
    // Fences & timestamps
    // -----------------------------------------------------------------------

    // P61/W10: cap fence waits to prevent indefinite hangs on unsignaled or stalled GPU fences.
    private static final long MAX_FENCE_WAIT_MS = 5_000L;
    private static final int FENCE_POOL_CAPACITY = 16;
    private static long gLastFenceWarnMs = 0L;
    private final PooledFence[] fencePool = new PooledFence[FENCE_POOL_CAPACITY];
    private int fencePoolSize = 0;

    private PooledFence acquireFence(long target) {
        PooledFence fence;
        synchronized (this.fencePool) {
            if (this.fencePoolSize > 0) {
                fence = this.fencePool[--this.fencePoolSize];
                this.fencePool[this.fencePoolSize] = null;
            } else {
                fence = new PooledFence();
            }
        }
        fence.reset(target);
        return fence;
    }

    private void releaseFence(PooledFence fence) {
        synchronized (this.fencePool) {
            if (!fence.pooled && this.fencePoolSize < FENCE_POOL_CAPACITY) {
                fence.pooled = true;
                this.fencePool[this.fencePoolSize++] = fence;
            }
        }
    }

    private final class PooledFence implements GpuFence {
        private long target;
        private boolean completed;
        private boolean pooled;

        void reset(long target) {
            this.target = target;
            this.completed = false;
            this.pooled = false;
        }

        @Override
        public boolean awaitCompletion(long timeoutMs) {
            if (this.completed) {
                return true;
            }
            long ctxHandle = Dx12CommandEncoderBackend.this.ctx;
            if (timeoutMs > 0L && Dx12CommandEncoderBackend.this.pendingSubmit) {
                Dx12CommandEncoderBackend.this.settlePendingSubmit();
            }
            long latestSubmitted = Dx12Native.dx12GetFenceValue(ctxHandle);
            long waitTarget = this.target;
            if (waitTarget > latestSubmitted) {
                if (Dx12CommandEncoderBackend.this.pendingSubmit || Dx12CommandEncoderBackend.this.listOpen) {
                    if (timeoutMs <= 0L) {
                        // Non-blocking poll while async submit is still in flight or list is open.
                        return false;
                    }
                    warnFenceRateLimited("[dx12] [W11] createFence await clamped unsubmitted target="
                        + waitTarget + " to latestSubmitted=" + latestSubmitted
                        + " (pendingSubmit=" + Dx12CommandEncoderBackend.this.pendingSubmit
                        + ", listOpen=" + Dx12CommandEncoderBackend.this.listOpen + ")");
                    waitTarget = latestSubmitted;
                } else {
                    // Never wait on a fence value that was not submitted to the GPU queue
                    // (e.g. an empty async submit that returned early without signaling N+1).
                    warnFenceRateLimited("[dx12] [W11] createFence await clamped unsubmitted target="
                        + waitTarget + " to latestSubmitted=" + latestSubmitted);
                    waitTarget = latestSubmitted;
                }
            }
            if (waitTarget <= 0L) {
                this.completed = true;
                return true;
            }
            long clampedMs = Math.max(0L, Math.min(timeoutMs, MAX_FENCE_WAIT_MS));
            long timeoutNs = clampedMs * 1_000_000L;
            this.completed = Dx12Native.dx12WaitForFence(ctxHandle, waitTarget, timeoutNs);
            if (!this.completed && clampedMs >= MAX_FENCE_WAIT_MS) {
                warnFenceRateLimited("[dx12] [W11] fence awaitCompletion timed out after "
                    + clampedMs + "ms (target=" + waitTarget
                    + ", latestSubmitted=" + latestSubmitted + ")");
            }
            return this.completed;
        }

        @Override
        public void close() {
            this.completed = true;
            Dx12CommandEncoderBackend.this.releaseFence(this);
        }
    }

    private static void warnFenceRateLimited(String message) {
        long now = System.currentTimeMillis();
        if (now - gLastFenceWarnMs >= 2_000L) {
            gLastFenceWarnMs = now;
            System.err.println(message);
            System.err.flush();
        }
    }

    @Override
    public GpuFence createFence() {
        // W11-B:
        //  - pendingSubmit: exact fence the in-flight P61 async submit will signal (preSubmitQueueFence + 1),
        //    preventing the stale-pendingSubmit N+2 phantom fence race when renderThreadFunc advances early.
        //  - listOpen: represent the currently open command list (will be submitted before next frame's
        //    MappableRingBuffer.currentBuffer()), fixing the W10-A arm/world flicker regression.
        //  - else: all work already submitted.
        final long target;
        if (this.pendingSubmit) {
            target = this.preSubmitQueueFence + 1L;
        } else if (this.listOpen) {
            target = Dx12Native.dx12GetFenceValue(this.ctx) + 1L;
        } else {
            target = Dx12Native.dx12GetFenceValue(this.ctx);
        }
        return this.acquireFence(target);
    }

    @Override
    public void writeTimestamp(GpuQueryPool pool, int index) {
        // P33：确保命令列表已打开
        Dx12StickyPass.flushIfOpen(this);
        this.ensureListOpen();
        Dx12Native.dx12WriteTimestamp(this.ctx, ((Dx12GpuQueryPool) pool).nativeHandle(), index);
    }

    // -----------------------------------------------------------------------
    // Submit lifecycle
    // -----------------------------------------------------------------------

    /**
     * Synchronous submit for short-lived upload-only encoders (e.g. buffer creation with initial data).
     * Bypasses dx12AsyncRenderBeginFrame so upload encoders never trigger a swapchain present or
     * collide with an in-flight async render frame.
     */
    void submitUploadSync() {
        Dx12StickyPass.flushIfOpen(this);
        this.flushPendingClears();
        Dx12Native.dx12BeginCommandList(this.ctx);
        this.invalidatePipelineCache();
        long submittedFence = Dx12Native.dx12Submit(this.ctx);
        this.markPendingCallbacksSubmitted(submittedFence);
        this.invalidatePipelineCache();
        this.listOpen = false;
        this.transientMemory.rotate();
    }

    @Override
    public void submit() {
        // P33 async：独立渲染线程流水线
        //
        // 流程：
        //   1. 记录当前 queue fence 值（= 上一帧的 submitQueueFence）
        //   2. 请求渲染线程开始新帧（通知它主线程已录制完毕）
        //   3. 等待渲染线程发 RECORDING_READY
        //   4. 主线程继续录制命令（render pass / clear / copy / draw）
        //   5. 通知渲染线程命令已就绪（set gEvtCommandsReady）
        //   6. 等待渲染线程完成提交 + present（submits + signal fence + present）
        //   7. 执行 post-submit 清理（transientMemory rotate、callback 等）
        //
        // P33 fix（帧序倒置修复）：allocator Reset + command list begin 由**主线程**
        //       在帧开始时完成（ensureListOpen → dx12BeginCommandList）。渲染线程
        //       只负责 Close + ExecuteCommandLists + Present，绝不再 Reset 列表——
        //       否则会丢弃主线程已录制的整帧命令，back buffer 永远不被写入，
        //       Present 只能显示未初始化内容（窗口闪烁各种颜色的根因）。

        // P61：先结算上一帧挂起的提交。正常路径已由 ensureListOpen() 结算，此处
        // 兜底（上一帧若没有任何绘制命令就不会走到 ensureListOpen）。必须早于
        // dx12AsyncRenderBeginFrame：后者要求 gAsyncRenderCtx 已被 waitComplete 置空。
        settlePendingSubmit();
        Dx12StickyPass.flushIfOpen(this);
        this.flushPendingClears();

        // P15 诊断：记录提交前的 fence 值
        long fenceBefore = Dx12Native.LOG_VERBOSE ? Dx12Native.dx12GetFenceValue(this.ctx) : 0L;

        // 步骤 2：请求渲染线程开始新帧
        boolean asyncStarted = Dx12Native.dx12AsyncRenderBeginFrame(this.ctx);
        if (!asyncStarted) {
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] submit: SYNC fallback (no active surface or previous frame pending) fence=" + fenceBefore);
                System.err.flush();
            }
            // 无 active surface（初始化阶段或窗口未创建），回退到同步路径
            // 同步路径：确保命令列表已打开（幂等：已打开则跳过 Reset），录制命令、提交
            Dx12Native.dx12BeginCommandList(this.ctx);
            this.invalidatePipelineCache();
            long submittedFence = Dx12Native.dx12Submit(this.ctx);
            this.markPendingCallbacksSubmitted(submittedFence);
            this.invalidatePipelineCache();
            this.listOpen = false;
            this.transientMemory.rotate();
            Dx12Device.dumpDebugLightmap();
            // 回调（截图/读回）统一推迟到下一帧开头、确认 GPU 完成后执行，
            // 否则这里读到的是尚未写入的 buffer（截图全黑/丢失）。
            return;
        }

        // 异步路径：命令已由上层框架在本次 submit() 之前录制完毕，
        // 渲染线程只负责 Close + Execute + Present。
        // 注意：不在此调用 dx12BeginCommandList（列表已由录制阶段打开）。
        this.inAsyncSubmit = true;
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] submit: ASYNC path fence=" + fenceBefore);
            System.err.flush();
        }

        // P3 插桩：记录本帧起点与相对上一帧的间隔（仅 DX12_PROF=1 生效）。
        final boolean prof = Dx12Native.PROF;
        final long profStart = prof ? System.nanoTime() : 0L;
        if (prof) {
            // 累加而非覆盖：否则只统计到最后一个间隔。
            if (gProfLastSubmitNs != 0) gProfIntervalNs += profStart - gProfLastSubmitNs;
            gProfLastSubmitNs = profStart;
        }

        // 步骤 3：等待渲染线程到达 RECORDING_READY。
        // 用 native 阻塞等待（WaitForSingleObject）取代原 sleep(1) 轮询：后者每帧在
        // 帧关键路径上引入约 1ms 的调度器休眠开销；阻塞等待为微秒级。超时保护不变。
        final boolean trace = prof || Dx12RenderProf.SPIKE_TRACE;
        long profT0 = trace ? System.nanoTime() : 0L;
        boolean recordingReady = Dx12Native.dx12AsyncRenderWaitRecordingReady(this.ctx, 5_000L);
        if (trace) {
            long dt = System.nanoTime() - profT0;
            if (prof) gProfRecordingReadyNs += dt;
            if (Dx12RenderProf.SPIKE_TRACE) Dx12RenderProf.lastRecordingReadyNs += dt;
        }
        if (!recordingReady) {
            // P41：渲染线程卡死，降级到 SYNC 模式避免整个游戏崩溃
            System.err.println("[dx12] [P41] asyncRenderWaitRecordingReady timeout after 5000ms — falling back to SYNC, ctx=0x"
                + Long.toHexString(this.ctx));
            System.err.flush();
            // 清除 gAsyncRenderCtx，防止下一个 asyncBeginFrame 被 "previous frame not complete" 拒绝
            Dx12Native.dx12ClearAsyncRenderCtx();
            this.needsNativeListCheck = true;
            Dx12Native.dx12BeginCommandList(this.ctx);
            this.invalidatePipelineCache();
            long submittedFence = Dx12Native.dx12Submit(this.ctx);
            this.markPendingCallbacksSubmitted(submittedFence);
            this.invalidatePipelineCache();
            this.listOpen = false;
            this.needsNativeListCheck = true;
            this.transientMemory.rotate();
            // 回调推迟到下一帧开头执行（见 flushDeferredCallbacks）。
            return;
        }

        // 步骤 4：命令已由上层框架在此 submit() 之前录制完毕（render pass、clear、copy、draw）
        //         无需额外操作。

        // 步骤 5：通知渲染线程所有命令已入队
        // W11-B: snapshot fence value before signaling render thread so pendingSubmit createFence()
        // targets preSubmitQueueFence + 1 instead of racing against renderThreadFunc advancing it.
        this.preSubmitQueueFence = Dx12Native.dx12GetFenceValue(this.ctx);
        Dx12Native.dx12AsyncSendCommandsReady(this.ctx);
        this.markPendingCallbacksSubmitted(0L);
        this.invalidatePipelineCache();
        this.listOpen = false;

        // 步骤 6（P61 多帧飞行-延迟结算）：本帧**不再**阻塞等待渲染线程完成提交。
        // 渲染线程此刻开始 Close+Execute+Signal+Present；主线程直接返回，把结算
        // 推迟到下一帧 ensureListOpen()/submit() 开头——中间隔着 MC 的 extract
        //（P50 实测 0.19-0.28ms），届时渲染线程早已完成，等待≈0。
        // 正确性：结算仍早于下一次 beginCommandList（见 settlePendingSubmit）。
        this.pendingSubmit = true;

        // 步骤 7：post-submit 清理（与旧同步 submit 保持一致）
        this.transientMemory.rotate();
        // P27: dx12Submit 已提交 GPU → 现在读回图集才是真实内容。
        if (Dx12Native.LOG_VERBOSE) {
            List<Dx12RenderPassBackend> atlasPasses = gPendingAtlasByCtx.remove(this.ctx);
            if (atlasPasses != null && !atlasPasses.isEmpty()) {
                for (Dx12RenderPassBackend dumpPass : atlasPasses) {
                    long h = dumpPass.colorTargetHandle();
                    if (!gDumpedAtlas.contains(h) && gDumpedAtlas.size() < MAX_ATLAS_DUMPS) {
                        gDumpedAtlas.add(h);
                        System.err.println("[dx12-java] P27 dump atlas (after submit) ctx=0x"
                            + Long.toHexString(this.ctx)
                            + " pass=" + dumpPass.pipelineLocation()
                            + " size=" + dumpPass.outputWidth() + "x" + dumpPass.outputHeight()
                            + " lastArea=" + dumpPass.areaX() + "," + dumpPass.areaY()
                            + " " + dumpPass.areaWidth() + "x" + dumpPass.areaHeight()
                            + " colorTex=0x" + Long.toHexString(h));
                        System.err.flush();
                        Dx12Native.dx12DumpTextureToFile(h,
                            "atlas_" + dumpPass.outputWidth() + "x" + dumpPass.outputHeight()
                            + "_" + Long.toHexString(h & 0xFFFF));
                    }
                }
            }
        }
        // P38 诊断：共享 encoder（device != null）的 submit 对应整帧提交；此时 lightmap 的
        // "Update light" pass 已执行，读回 16×16 光照纹理是真实内容。最多 dump MAX_LIGHTMAP_DUMPS 次、
        // 间隔 LIGHTMAP_DUMP_INTERVAL 帧，降低 waitIdle 同步气泡与日志量。
        if (this.device != null && Dx12Native.LOG_VERBOSE
            && dx12DebugLightmapDumps < MAX_LIGHTMAP_DUMPS) {
            long lmh = Dx12Device.getDebugLightmapHandle();
            if (lmh != 0L) {
                ++dx12DebugLightmapTick;
                // 整帧 submit 满 LIGHTMAP_DUMP_INTERVAL 次触发一次（近似每 ~120 帧）
                if (dx12DebugLightmapTick % LIGHTMAP_DUMP_INTERVAL == 0) {
                    ++dx12DebugLightmapDumps;
                    System.err.println("[dx12-java] P38 dump lightmap #" + dx12DebugLightmapDumps
                        + " tex=0x" + Long.toHexString(lmh) + " after submit");
                    System.err.flush();
                    Dx12Native.dx12DumpTextureToFile(lmh, "lightmap_" + dx12DebugLightmapDumps);
                }
            }
        }
        // 读回/截图回调统一推迟到下一帧开头（flushDeferredCallbacks）执行：
        // P61 多帧流水线在 submit() 里并不会等 GPU 执行完，这里立刻跑回调会
        // 读到还没写入的 buffer（截图黑屏/直接失败）。
        // P15: 每 30 帧打印一次 submit 摘要
        if (Dx12Native.LOG_VERBOSE && (fenceBefore % 30L) == 0) {
            System.err.println("[dx12-java] submit(async): frame=" + fenceBefore
                + " ctx=" + Long.toHexString(this.ctx));
            System.err.flush();
        }
        // P3 插桩：至少 PROF_INTERVAL 帧且间隔 >= 2.0s 输出一次各阶段耗时均值（ms），去掉渲染线程 flush 阻塞。
        if (prof) {
            ++gProfAsyncFrames;
            long profNow = System.nanoTime();
            gProfTotalNs += profNow - profStart;
            if (gProfLastReportNs == 0L) {
                gProfLastReportNs = profNow;
            }
            if (gProfAsyncFrames >= PROF_INTERVAL && (profNow - gProfLastReportNs) >= PROF_REPORT_INTERVAL_NS) {
                long n = gProfAsyncFrames;
                double inv = 1.0 / n;
                System.err.println("[dx12-java] P3 prof n=" + n
                    + " frameInterval=" + profMs(gProfIntervalNs * inv)
                    + "ms recordingReady=" + profMs(gProfRecordingReadyNs * inv)
                    + "ms waitSubmit=" + profMs(gProfWaitSubmitNs * inv)
                    + "ms submitTotal=" + profMs(gProfTotalNs * inv) + "ms");
                // P3 绘制热路径：判断帧时间花在 mod 绘制路径还是 MC 自身逻辑。
                System.err.println("[dx12-java] P3 draw: batches/frame=" + (Dx12RenderPassBackend.gProfMultiBatches * inv)
                    + " draws/frame=" + (Dx12RenderPassBackend.gProfMultiDraws * inv)
                    + " batchPath=" + profMs(Dx12RenderPassBackend.gProfMultiPathNs * inv) + "ms"
                    + " drawIndexedCalls/frame=" + (Dx12RenderPassBackend.gProfDrawIndexedCalls * inv)
                    + " drawIndexed=" + profMs(Dx12RenderPassBackend.gProfDrawIndexedNs * inv) + "ms");
                // P3b：并行批量路径四段拆分（主线程串行 vs worker 并行）。
                System.err.println("[dx12-java] P3 batch: build=" + profMs(Dx12RenderPassBackend.gProfBuildNs * inv)
                    + "ms prepare=" + profMs(Dx12RenderPassBackend.gProfPrepareNs * inv)
                    + "ms workers=" + profMs(Dx12RenderPassBackend.gProfWorkersNs * inv)
                    + "ms execute=" + profMs(Dx12RenderPassBackend.gProfExecuteNs * inv)
                    + "ms fallbacks=" + (Dx12RenderPassBackend.gProfFallbacks * inv)
                    + " | P62 batchDraws=" + Dx12RenderPassBackend.gProfSharedBatchDraws
                    + " vbSame=" + Dx12RenderPassBackend.gProfSameVbBuf
                    + " vbSameOff=" + Dx12RenderPassBackend.gProfSameVbOff
                    + " ibSame=" + Dx12RenderPassBackend.gProfSameIbBuf
                    + " ibSameType=" + Dx12RenderPassBackend.gProfSameIdxType
                    + " | batches=" + Dx12RenderPassBackend.gProfBatches
                    + " sharedDesc=" + Dx12RenderPassBackend.gProfSharedDescBatches
                    + " singleBundle=" + Dx12RenderPassBackend.gProfSingleBundles
                    + " srvVaryFallback=" + Dx12RenderPassBackend.gProfSrvVaryFallbacks
                    + " slots=" + Dx12RenderPassBackend.gProfSlotsTotal
                    + " | P62b bc=" + Dx12RenderPassBackend.gProfBcTotal
                    + " cbvVary=" + Dx12RenderPassBackend.gProfCbvVary
                    + " cbvSame=" + Dx12RenderPassBackend.gProfCbvSame
                    + " srvVary=" + Dx12RenderPassBackend.gProfSrvVary
                    + " srvSame=" + Dx12RenderPassBackend.gProfSrvSame
                    + " vbSlotSame=" + Dx12RenderPassBackend.gProfVbSlotSame);
                Dx12RenderPassBackend.gProfMultiBatches = 0;
                Dx12RenderPassBackend.gProfMultiDraws = 0;
                Dx12RenderPassBackend.gProfMultiPathNs = 0;
                Dx12RenderPassBackend.gProfDrawIndexedCalls = 0;
                Dx12RenderPassBackend.gProfDrawIndexedNs = 0;
                Dx12RenderPassBackend.gProfBuildNs = 0;
                Dx12RenderPassBackend.gProfPrepareNs = 0;
                Dx12RenderPassBackend.gProfWorkersNs = 0;
                Dx12RenderPassBackend.gProfExecuteNs = 0;
                Dx12RenderPassBackend.gProfFallbacks = 0;
                Dx12RenderPassBackend.gProfSharedBatchDraws = 0;
                Dx12RenderPassBackend.gProfSameVbBuf = 0;
                Dx12RenderPassBackend.gProfSameVbOff = 0;
                Dx12RenderPassBackend.gProfSameIbBuf = 0;
                Dx12RenderPassBackend.gProfSameIdxType = 0;
                Dx12RenderPassBackend.gProfBatches = 0;
                Dx12RenderPassBackend.gProfSharedDescBatches = 0;
                Dx12RenderPassBackend.gProfSingleBundles = 0;
                Dx12RenderPassBackend.gProfSrvVaryFallbacks = 0;
                Dx12RenderPassBackend.gProfSlotsTotal = 0;
                Dx12RenderPassBackend.gProfBcTotal = 0;
                Dx12RenderPassBackend.gProfCbvVary = 0;
                Dx12RenderPassBackend.gProfCbvSame = 0;
                Dx12RenderPassBackend.gProfSrvVary = 0;
                Dx12RenderPassBackend.gProfSrvSame = 0;
                Dx12RenderPassBackend.gProfVbSlotSame = 0;
                gProfIntervalNs = 0; gProfRecordingReadyNs = 0;
                gProfWaitSubmitNs = 0; gProfTotalNs = 0;
                gProfAsyncFrames = 0;
                gProfLastReportNs = profNow;
            }
        }
        this.inAsyncSubmit = false;
    }

    public void close() {
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] close: begin");
            System.err.flush();
        }
        // P61：close 前必须结算挂起的异步提交。两条路径都危险：
        //   1. 临时 encoder（device == null）：close() 末尾立即 dx12DestroyCommandEncoder，
        //      若渲染线程仍在 Close+Execute+Signal 该 ctx，销毁会与其竞争 → 悬空/崩溃。
        //   2. 共享 encoder：Dx12Device.close() 在 encoder.close() 之后同样立即
        //      dx12DestroyCommandEncoder。
        // 结算后 gAsyncRenderCtx 已置空，渲染线程不再触碰本 ctx，EndRenderPass/
        // EndCommandList/Destroy 才是安全的。
        settlePendingSubmit();
        this.drainDeferredCallbacksOnClose();
        Dx12StickyPass.flushIfOpen(this);
        this.flushPendingClears();
        if (this.currentRenderPass != null) {
            Dx12Native.dx12EndRenderPass(this.ctx);
            if (this.currentRenderPass == this.reusableRenderPass) {
                this.currentRenderPass.clearPassRefs();
                this.reusablePassInUse = false;
            }
            this.currentRenderPass = null;
        }
        Dx12Native.dx12EndCommandList(this.ctx);
        this.invalidatePipelineCache();
        this.listOpen = false;
        // 共享 encoder（device != null）由 Dx12Device.close() 负责销毁 CommandContext，
        // 此处不调用 dx12DestroyCommandEncoder，避免 CubeMap.render() 等内部调用
        // close() 时意外销毁共享 ctx 导致后续渲染使用悬空指针。
        // 临时/一次性 encoder（device == null，如 createBuffer(data)）仍调用
        // dx12DestroyCommandEncoder，保证资源在 fence 等待后安全释放。
        if (this.device == null) {
            Dx12Native.dx12DestroyCommandEncoder(this.ctx);
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] close: after destroyCommandEncoder");
                System.err.flush();
            }
        }
        this.transientMemory.close();
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] close: after transientMemory.close");
            System.err.flush();
        }
    }
}
