package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.buffers.TransientMemory;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * D3D12-backed {@link TransientMemory}, mirroring the official
 * {@code VulkanTransientMemory} lifecycle.
 *
 * <p>P54：staging 上传路径改用「块分配器」而非每次分配都新建 D3D12 committed buffer。
 * 此前 {@code uploadStaging} 每次调用都会 {@code new Dx12GpuBuffer} 两次（一个 UPLOAD
 * staging + 一个 DEFAULT 目标），而 {@code CommandEncoder.writeToBuffer} 每帧调用数十次
 * → 每帧上百次 {@code dx12CreateBuffer}（P53 采样中 {@code Dx12Native.dx12CreateBuffer}
 * 占渲染线程 ~16%）。官方 {@code VulkanTransientMemory} 用 512KB
 * {@code TransientBlockAllocator} 复用块，本类按同样的思路在**帧内 bump 分配**：
 * 一个 512KB 的 UPLOAD 块按偏移切分给多次上传，块随帧 {@link #rotate()} 在
 * {@link #FRAMES_IN_FLIGHT} 帧后释放。
 *
 * <p>Buffers allocated during one frame are retained for {@link #FRAMES_IN_FLIGHT}
 * frames (matching the native double-buffered submit) and released on
 * {@link #rotate()}, which the encoder calls on every {@code submit()}.
 *
 * <p>{@code allocateGpuMapped} uses a ring buffer of 3 UPLOAD heap buffers
 *（镜像 {@code MappableRingBuffer} 的 3 路轮换）：每帧 rotate() 切换到下一路，
 * 当前路的 offset 在该帧内单调递增。这保证了每帧 DynamicUniforms 等使用
 * allocateGpuMapped 的代码都能拿到新的独立偏移，而非复用同一缓冲起始处。
 */
@Environment(EnvType.CLIENT)
public class Dx12TransientMemory implements TransientMemory {
    static final int FRAMES_IN_FLIGHT = 4;

    /**
     * 纯 Java 动态 PoT 扩容/滞后缩容尺寸器（供 {@link Dx12TransientMemory} 和单元测试共用，
     * 不依赖 native DLL 或 Minecraft 类初始化）。
     */
    static final class UboRingSizer {
        static final long MIN_CAPACITY = 2L * 1024L * 1024L;
        static final long MAX_CAPACITY = 8L * 1024L * 1024L;
        static final long SHRINK_FLOOR_KEEP_CAP = 2L * 1024L * 1024L;
        static final int SHRINK_HYSTERESIS_FRAMES = 3600;

        private long currentCapacity;
        private int lowUsageFrames;

        UboRingSizer() {
            this(MIN_CAPACITY);
        }

        UboRingSizer(long initialCapacity) {
            this.currentCapacity = clampCapacity(initialCapacity);
            this.lowUsageFrames = 0;
        }

        long currentCapacity() {
            return currentCapacity;
        }

        int lowUsageFrames() {
            return lowUsageFrames;
        }

        long recordFrameUsage(long bytesUsed) {
            long used = Math.max(0L, bytesUsed);
            if (used > currentCapacity) {
                long next = nextPow2(used);
                currentCapacity = next > MAX_CAPACITY ? MAX_CAPACITY : Math.max(MIN_CAPACITY, next);
                lowUsageFrames = 0;
            } else if (used <= (currentCapacity >>> 2) && currentCapacity > SHRINK_FLOOR_KEEP_CAP) {
                // currentCapacity is always a PoT >= 2MB, so used <= (cap >>> 2) == (used * 4L <= cap) with no overflow.
                // Keep <= 2MB sticky during active gameplay to avoid 256KB <-> 512KB <-> 1MB <-> 2MB shrink/regrow churn.
                lowUsageFrames++;
                if (lowUsageFrames >= SHRINK_HYSTERESIS_FRAMES) {
                    currentCapacity = Math.max(SHRINK_FLOOR_KEEP_CAP, currentCapacity >>> 1);
                    lowUsageFrames = 0;
                }
            } else {
                lowUsageFrames = 0;
            }
            return currentCapacity;
        }

        static long nextPow2(long v) {
            if (v <= 1L) {
                return 1L;
            }
            if (v >= (1L << 62)) {
                return 1L << 62;
            }
            return Long.highestOneBit(v - 1L) << 1;
        }

        private static long clampCapacity(long cap) {
            if (cap <= MIN_CAPACITY) {
                return MIN_CAPACITY;
            }
            if (cap >= MAX_CAPACITY) {
                return MAX_CAPACITY;
            }
            return nextPow2(cap);
        }
    }

    private final long ctx;
    private final Deque<List<Dx12GpuBuffer>> frames = new ArrayDeque<>();
    private List<Dx12GpuBuffer> frame = new ArrayList<>();
    private final RecyclePolling recyclePolling = new RecyclePolling();
    private final BackgroundVertexCopy backgroundCopy = new BackgroundVertexCopy();
    private long submitSeq = 0L;
    private long lastRotateNanos = 0L;
    private boolean closed;
    /**
     * 懒加载打开命令列表的回调（由 {@link Dx12CommandEncoderBackend#ensureListOpen} 提供）。
     * 上传（copyBufferToBuffer）属于命令录制操作，必须在 listOpen=1 时执行。
     * 资源重载（如 {@code CubeMapTexture.doLoad}）会在帧外调用 uploadStaging，
     * 此时上一帧已提交、命令列表已关闭，若不重新打开就会抛
     * "dx12CopyBuffer: copyBufferToBuffer: no open command list" → 资源包加载失败。
     */
    private final Runnable ensureListOpen;
    private final TransientMemoryUboRing uboRing = new TransientMemoryUboRing();
    private final TransientMemoryStagingPool stagingPool = new TransientMemoryStagingPool();

    Dx12TransientMemory(long ctx, Runnable ensureListOpen) {
        this.ctx = ctx;
        this.ensureListOpen = ensureListOpen;
    }

    private void register(Dx12GpuBuffer buffer) {
        this.frame.add(buffer);
    }

    @Override
    public ByteBuffer allocateCpu(long size, long alignment, long minimumAllocation, long elementSize) {
        if (size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("allocateCpu larger than 2GB is not supported");
        }
        return ByteBuffer.allocateDirect((int) size);
    }

    @Override
    public GpuBufferSlice.MappedView allocateStaging(long size, long alignment,
        @GpuBuffer.Usage int usage, long minimumAllocation, long elementSize) {
        long offset = this.stagingPool.allocateInStagingBlock(size, alignment, this::register);
        return this.stagingPool.currentBlock().map(offset, size, false, true);
    }

    @Override
    public GpuBufferSlice allocateGpu(long size, long alignment,
        @GpuBuffer.Usage int usage, long minimumAllocation, long elementSize) {
        Dx12GpuBuffer buffer = new Dx12GpuBuffer(usage | GpuBuffer.USAGE_COPY_DST, size);
        this.register(buffer);
        return buffer.slice();
    }

    @Override
    public GpuBufferSlice.MappedView allocateGpuMapped(long size, long alignment,
        @GpuBuffer.Usage int usage, long minimumAllocation, long elementSize) {
        return this.uboRing.allocate(size, alignment, usage, this::register);
    }

    /**
     * 专供 buffer-to-buffer 拷贝（{@code writeToBuffer}）的 staging 上传路径：
     * 使用 256B 对齐（无需纹理 {@code PLACED_FOOTPRINT} 的 512B 对齐），并避免 {@code duplicate()} 分配。
     */
    GpuBufferSlice uploadBufferStaging(ByteBuffer data) {
        return TransientMemoryUploader.uploadBufferStaging(
            this.stagingPool, this.backgroundCopy, data, this::register);
    }

    @Override
    public GpuBufferSlice uploadStaging(List<ByteBuffer> data, long alignment,
        @GpuBuffer.Usage int usage, long minimumAllocation, long elementSize) {
        return TransientMemoryUploader.uploadStaging(
            this.stagingPool, this.backgroundCopy, data, alignment, this::register);
    }

    @Override
    public GpuBufferSlice uploadGpu(List<ByteBuffer> data, long alignment,
        @GpuBuffer.Usage int usage, long minimumAllocation, long elementSize) {
        long total = 0;
        for (ByteBuffer buffer : data) {
            total += buffer.remaining();
        }
        return TransientMemoryUploader.upload(
            this.ctx, this.ensureListOpen, data, usage, total, this::register);
    }

    @Override
    public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> data,
        long alignment, @GpuBuffer.Usage int usage) {
        return TransientMemoryUploader.multiUploadStaging(
            this.stagingPool, data, alignment, this::register);
    }

    @Override
    public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> data,
        long alignment, @GpuBuffer.Usage int usage) {
        return TransientMemoryUploader.multiUpload(
            this.ctx, this.ensureListOpen, data, usage, this::register);
    }

    /**
     * Called by the encoder on every {@code submit()}: retire this frame's
     * buffers (keep {@link #FRAMES_IN_FLIGHT} frames alive, matching the native
     * fence wait of value-2) and release the oldest frame.
     *
     * <p>同时 rotate allocateGpuMapped ring buffer：切换至下一路，使新帧的 uniform
     * 写入不会覆盖仍在被 GPU 读取的旧帧数据。
     */
    void rotate() {
        if (this.closed) {
            return;
        }
        long nowNanos = System.nanoTime();
        if (this.lastRotateNanos != 0L) {
            this.backgroundCopy.recordFrameNanos(nowNanos - this.lastRotateNanos);
        }
        this.lastRotateNanos = nowNanos;
        long currentSubmit = ++this.submitSeq;
        // P54：归还本帧用过的 staging 块到本路池。必须在 frame 入队**之前**处理：
        // 超出池容量的块会被登记进本帧，从而随该帧在 FRAMES_IN_FLIGHT 帧后 close。
        this.stagingPool.recycle(this.frame);
        this.frames.addLast(this.frame);
        List<Dx12GpuBuffer> nextFrame = null;
        if (!this.recyclePolling.shouldSkipPoll(currentSubmit)) {
            while (this.frames.size() > FRAMES_IN_FLIGHT) {
                List<Dx12GpuBuffer> old = this.frames.removeFirst();
                for (Dx12GpuBuffer buffer : old) {
                    buffer.close();
                }
                old.clear();
                nextFrame = old;
            }
            this.recyclePolling.markPending(currentSubmit);
        }
        this.frame = nextFrame != null ? nextFrame : new ArrayList<>();
        this.uboRing.rotate(this::register);
    }

    void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.backgroundCopy.shutdown();
        this.recyclePolling.reset();
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] transientMemory.close: current=" + this.frame.size()
                + " queuedFrames=" + this.frames.size());
        }
        for (Dx12GpuBuffer buffer : this.frame) {
            buffer.close();
        }
        this.frame = new ArrayList<>();
        for (List<Dx12GpuBuffer> old : this.frames) {
            for (Dx12GpuBuffer buffer : old) {
                buffer.close();
            }
        }
        this.frames.clear();
        this.stagingPool.close();
        this.uboRing.close();
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] transientMemory.close: done");
        }
    }
}
