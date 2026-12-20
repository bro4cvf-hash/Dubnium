package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.TransientMemory;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.ArrayDeque;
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
    static final int FRAMES_IN_FLIGHT = 2;
    /** allocateGpuMapped ring buffer 路数（镜像 MappableRingBuffer.BUFFER_COUNT=3）。 */
    private static final int UBO_RING_COUNT = 3;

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

    /** P54：staging 块的基准大小（对齐官方 TransientBlockAllocator 的 512KB）。 */
    private static final long STAGING_BLOCK_SIZE = 512L * 1024L;
    /**
     * P54：块内子分配的最小对齐。上传块同时服务 buffer 拷贝（{@code writeToBuffer}）
     * 与纹理上传（{@code writeToTexture}/{@code copyBufferToTexture}）。后者在 native
     * 侧以 {@code D3D12_TEXTURE_COPY_TYPE_PLACED_FOOTPRINT} 的 {@code Offset=srcOffset}
     * 直接做 {@code CopyTextureRegion}，而 D3D12 要求 Placement 偏移是
     * {@code D3D12_TEXTURE_DATA_PLACEMENT_ALIGNMENT}（512）的倍数。改动前每个 staging
     * 缓冲都是新建的（偏移恒为 0），块分配后必须显式保证 512 对齐，否则纹理上传偏移
     * 只有 256 对齐会触发校验失败/内容错乱。浪费的填充极有限（512KB 块可容纳 1024 个
     * 小分配）。
     */
    /** 仅 buffer-to-buffer 上传使用的最小对齐（D3D12 CBV 要求 256B）。 */
    private static final long UNIFORM_BLOCK_ALIGNMENT = 256L;
    private static final long MIN_BLOCK_ALIGNMENT = 512L;
    /** 仅对 >= 64 KiB 的直接 off-heap 拷贝启用后台分块拷贝。 */
    private static final long BG_COPY_THRESHOLD_BYTES = 64L * 1024L;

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

    // allocateGpuMapped ring buffer（每路独立记录容量，便于 rotate() 懒替换）
    private final Dx12GpuBuffer[] uboRing = new Dx12GpuBuffer[UBO_RING_COUNT];
    private final long[] uboRingCapacities = new long[UBO_RING_COUNT];
    private final UboRingSizer uboRingSizer = new UboRingSizer();
    /** 本帧 allocateGpuMapped 累计字节数（含 ring 分配与 overflow/oversized 分配）。 */
    private long frameUboBytesUsed = 0L;
    /** 当前正在写入的 ring buffer 路索引。 */
    private int uboRingIdx = 0;
    /** 当前路的已用字节数（从 0 开始单调递增；每帧固定独占 1 路，超出后回退独立缓冲）。 */
    private long uboRingOffset = 0L;

    // P54：staging 块池（UPLOAD heap，主机可见）。
    // 早期实现每帧 rotate() 都把 stagingBlock 置空 → 下一帧首次上传必然
    // new Dx12GpuBuffer → 每帧至少一次 CreateCommittedResource（P53 采样中
    // dx12CreateBuffer 仍占 ~9%）。改为 3 路块池轮转：帧 N 用完的块归还到 P[N%3]，
    // 该池最早在帧 N+3 才再次被取用，天然保证「块被复用时 GPU 早已执行完帧 N 的
    // 拷贝」（3 > FRAMES_IN_FLIGHT=2，与既有 frames 队列的退役语义一致）。
    private static final int STAGING_POOL_COUNT = 3;
    /** 单路池常驻字节上限：超出者不入池，改走 frame 生命周期延迟释放，防止常驻内存失控。 */
    private static final long MAX_POOL_BYTES_PER_POOL = 12L * 1024L * 1024L;
    /** 超过该大小的单次上传块不入池，避免个别超大上传把常驻内存抬上去。 */
    private static final long MAX_POOLED_BLOCK_SIZE = 8L * 1024L * 1024L;

    private final List<ArrayDeque<Dx12GpuBuffer>> stagingPools = List.of(
        new ArrayDeque<>(), new ArrayDeque<>(), new ArrayDeque<>());
    /** 各池当前常驻字节数（与 {@link #stagingPools} 一一对应，用于容量控制）。 */
    private final long[] stagingPoolBytes = new long[STAGING_POOL_COUNT];
    private int stagingPoolIdx = 0;
    /** 本帧正在填充的 staging 块；为空表示本帧尚未分配。 */
    private Dx12GpuBuffer stagingBlock;
    /** 当前 staging 块是否可以归还进池（超大块不入池，交由 frames 生命周期释放）。 */
    private boolean stagingBlockPooled = false;
    private long stagingBlockUsed = 0L;
    /**
     * 本帧内「写满后被替换下来」的入池块。{@link #stagingBlock} 只保存当前正在填充的
     * 那一块；一帧内若上传量超过单块容量会出现多块，其余块暂存于此，待 {@link #rotate()}
     * 一并归还池（超大块在分配时已登记进 frame，无需在此跟踪）。
     */
    private final List<Dx12GpuBuffer> retiredPooledStagingBlocks = new ArrayList<>();

    Dx12TransientMemory(long ctx, Runnable ensureListOpen) {
        this.ctx = ctx;
        this.ensureListOpen = ensureListOpen;
        // 预分配 3 路 UPLOAD 缓冲（同 MappableRingBuffer 构造时的 3 个 buffer）
        // 由 Dx12TransientMemory 自身持有，仅在 close() 或被更大缓冲替换延迟释放时 close。
        long initialUboCapacity = uboRingSizer.currentCapacity();
        for (int i = 0; i < UBO_RING_COUNT; i++) {
            uboRing[i] = new Dx12GpuBuffer(
                GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, initialUboCapacity);
            uboRingCapacities[i] = initialUboCapacity;
        }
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
        long offset = allocateInStagingBlock(size, alignment);
        return this.stagingBlock.map(offset, size, false, true);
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
        // 镜像 VulkanTransientMemory.allocateGpuMapped：在 ring buffer 当前路中分配，
        // 超过 BLOCK_SIZE 时自动切换到下一路（rotate）。
        long align = Math.max(UNIFORM_BLOCK_ALIGNMENT, alignment);
        long slotCap = uboRingCapacities[uboRingIdx];
        if (size > slotCap) {
            recordUboBytes(size);
            Dx12GpuBuffer big = new Dx12GpuBuffer(
                usage | GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, size);
            this.register(big);
            return big.map(0L, size, false, true);
        }
        long alignedOffset = roundUpSafe(uboRingOffset, align);
        if (alignedOffset > slotCap || size > slotCap - alignedOffset) {
            // 每帧独占 1 路 ring（3 路 > FRAMES_IN_FLIGHT=2），不可在帧内推进 uboRingIdx，
            // 否则下一帧 rotate() 会提前复用仍在 GPU 上飞行的路；超出时回退独立 frame 登记缓冲。
            recordUboBytes(size);
            Dx12GpuBuffer overflow = new Dx12GpuBuffer(
                usage | GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, size);
            this.register(overflow);
            return overflow.map(0L, size, false, true);
        }
        Dx12GpuBuffer buf = uboRing[uboRingIdx];
        long nextOffset = alignedOffset + size;
        recordUboBytes(nextOffset - uboRingOffset);
        uboRingOffset = nextOffset;
        return buf.map(alignedOffset, size, false, true);
    }

    /**
     * 专供 buffer-to-buffer 拷贝（{@code writeToBuffer}）的 staging 上传路径：
     * 使用 256B 对齐（无需纹理 {@code PLACED_FOOTPRINT} 的 512B 对齐），并避免 {@code duplicate()} 分配。
     */
    GpuBufferSlice uploadBufferStaging(ByteBuffer data) {
        int total = data.remaining();
        if (total == 0) {
            throw new IllegalArgumentException("Cannot upload zero bytes");
        }
        long offset = allocateInStagingBlock(total, UNIFORM_BLOCK_ALIGNMENT, true);
        if (total >= BG_COPY_THRESHOLD_BYTES && data.isDirect() && BackgroundVertexCopy.isEnabled()) {
            try {
                try (GpuBufferSlice.MappedView view = this.stagingBlock.map(offset, total, false, true)) {
                    this.backgroundCopy.copyBytes(data, view.data());
                    return this.stagingBlock.slice(offset, total);
                }
            } catch (Throwable ignored) {
                // Fall back to inline copy on any error.
            }
        }
        if (!this.stagingBlock.tryWriteDirect(offset, data)) {
            try (GpuBufferSlice.MappedView view = this.stagingBlock.map(offset, total, false, true)) {
                ByteBuffer dst = view.data();
                int srcPos = data.position();
                dst.put(dst.position(), data, srcPos, total);
                data.position(srcPos + total);
            }
        }
        return this.stagingBlock.slice(offset, total);
    }

    @Override
    public GpuBufferSlice uploadStaging(List<ByteBuffer> data, long alignment,
        @GpuBuffer.Usage int usage, long minimumAllocation, long elementSize) {
        // P54：不再为每次上传新建 DEFAULT 目标缓冲 + UPLOAD staging 缓冲，而是直接把
        // 数据写进本帧的 512KB UPLOAD 块，返回块内切片供调用方做一次 CopyBufferRegion。
        // 官方 VulkanCommandEncoder.writeToBuffer 同样只做「staging -> 目标」一次拷贝。
        long total = 0;
        for (ByteBuffer buffer : data) {
            total += buffer.remaining();
        }
        if (total == 0) {
            throw new IllegalArgumentException("Cannot upload zero bytes");
        }
        if (Dx12Native.LOG_VERBOSE) {
            checkForNanInfinity(data, "uploadStaging");
        }
        long offset = allocateInStagingBlock(total, alignment);
        if (total >= BG_COPY_THRESHOLD_BYTES && BackgroundVertexCopy.isEnabled()) {
            try {
                try (GpuBufferSlice.MappedView view = this.stagingBlock.map(offset, total, false, true)) {
                    ByteBuffer dst = view.data();
                    if (dst.isDirect()) {
                        long dstBase = org.lwjgl.system.MemoryUtil.memAddress(dst);
                        long dstOff = 0L;
                        boolean queuedAny = false;
                        boolean allDirectSrc = true;
                        for (int i = 0, size = data.size(); i < size; i++) {
                            ByteBuffer buffer = data.get(i);
                            if (!buffer.isDirect()) {
                                allDirectSrc = false;
                                break;
                            }
                        }
                        if (allDirectSrc) {
                            for (int i = 0, size = data.size(); i < size; i++) {
                                ByteBuffer buffer = data.get(i);
                                int len = buffer.remaining();
                                if (len <= 0) {
                                    continue;
                                }
                                long srcAddr = org.lwjgl.system.MemoryUtil.memAddress(buffer);
                                this.backgroundCopy.add(srcAddr, dstBase + dstOff, len);
                                dstOff += len;
                                queuedAny = true;
                            }
                            if (queuedAny) {
                                this.backgroundCopy.dispatch();
                                this.backgroundCopy.finish();
                                return this.stagingBlock.slice(offset, total);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Fall back to inline copy on any error.
            }
        }
        long writeOff = offset;
        boolean allDirect = true;
        for (int i = 0, size = data.size(); i < size; i++) {
            ByteBuffer buffer = data.get(i);
            int len = buffer.remaining();
            if (len <= 0) {
                continue;
            }
            int savedPos = buffer.position();
            if (!this.stagingBlock.tryWriteDirect(writeOff, buffer)) {
                allDirect = false;
                break;
            }
            // Preserve caller ByteBuffer position to match uploadStaging's previous semantics.
            buffer.position(savedPos);
            writeOff += len;
        }
        if (!allDirect) {
            try (GpuBufferSlice.MappedView view = this.stagingBlock.map(offset, total, false, true)) {
                ByteBuffer dst = view.data();
                int dstPos = dst.position();
                for (ByteBuffer buffer : data) {
                    int len = buffer.remaining();
                    if (len > 0) {
                        dst.put(dstPos, buffer, buffer.position(), len);
                        dstPos += len;
                    }
                }
                dst.position(dstPos);
            }
        }
        return this.stagingBlock.slice(offset, total);
    }

    @Override
    public GpuBufferSlice uploadGpu(List<ByteBuffer> data, long alignment,
        @GpuBuffer.Usage int usage, long minimumAllocation, long elementSize) {
        long total = 0;
        for (ByteBuffer buffer : data) {
            total += buffer.remaining();
        }
        return this.upload(data, usage, total);
    }

    @Override
    public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> data,
        long alignment, @GpuBuffer.Usage int usage) {
        if (data.isEmpty()) {
            return List.of();
        }
        if (Dx12Native.LOG_VERBOSE) {
            checkForNanInfinity(data, "multiUploadStaging");
        }
        // P54：每个输入在本帧 staging 块内独立占一段，全部返回块内切片。
        List<GpuBufferSlice> result = new ArrayList<>(data.size());
        for (ByteBuffer buffer : data) {
            int length = buffer.remaining();
            long offset = allocateInStagingBlock(length, alignment);
            if (length > 0) {
                int savedPos = buffer.position();
                if (this.stagingBlock.tryWriteDirect(offset, buffer)) {
                    buffer.position(savedPos);
                } else {
                    try (GpuBufferSlice.MappedView view = this.stagingBlock.map(offset, length, false, true)) {
                        ByteBuffer dst = view.data();
                        dst.put(dst.position(), buffer, savedPos, length);
                    }
                }
            }
            result.add(this.stagingBlock.slice(offset, length));
        }
        return result;
    }

    @Override
    public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> data,
        long alignment, @GpuBuffer.Usage int usage) {
        return this.multiUpload(data, usage);
    }

    /**
     * P54：在本帧 staging 块内按 {@code alignment}（至少
     * {@link #MIN_BLOCK_ALIGNMENT}）bump 分配 {@code size} 字节，返回块内偏移。
     * 当前块放不下时把旧块暂存起来、再取一块新的。新块优先复用本路池中的空闲块，
     * 池空（或块过小）才新建；超大块不入池，登记进本帧随 frame 生命周期释放。
     */
    private long allocateInStagingBlock(long size, long alignment) {
        return allocateInStagingBlock(size, alignment, false);
    }

    private long allocateInStagingBlock(long size, long alignment, boolean bufferOnly) {
        long minAlign = bufferOnly ? UNIFORM_BLOCK_ALIGNMENT : MIN_BLOCK_ALIGNMENT;
        long align = Math.max(minAlign, alignment);
        if (this.stagingBlock == null) {
            this.stagingBlock = acquireStagingBlock(size, align);
        }
        long offset = roundUp(this.stagingBlockUsed, align);
        if (offset + size > this.stagingBlock.size()) {
            // 当前块写满：入池块暂存待 rotate 归还，超大块已登记 frame，均无需在此 close。
            if (this.stagingBlockPooled) {
                this.retiredPooledStagingBlocks.add(this.stagingBlock);
            }
            this.stagingBlock = acquireStagingBlock(size, align);
            offset = 0L;
        }
        this.stagingBlockUsed = offset + size;
        return offset;
    }

    /**
     * 取得一块 staging（UPLOAD heap）并设置 {@link #stagingBlockPooled}：
     * <ul>
     *   <li>需要的大小 ≤ {@link #MAX_POOLED_BLOCK_SIZE}：优先复用本路池中足够大的块，
     *       否则新建一块（入池管理，不登记 frame）；</li>
     *   <li>更大：不入池，新建后登记进本帧，随 frame 在 {@link #FRAMES_IN_FLIGHT} 帧后释放。</li>
     * </ul>
     */
    private Dx12GpuBuffer acquireStagingBlock(long size, long align) {
        long blockSize = Math.max(STAGING_BLOCK_SIZE, roundUp(size, align));
        if (blockSize > MAX_POOLED_BLOCK_SIZE) {
            this.stagingBlockPooled = false;
            Dx12GpuBuffer big = new Dx12GpuBuffer(
                GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, blockSize);
            this.register(big);
            return big;
        }
        this.stagingBlockPooled = true;
        ArrayDeque<Dx12GpuBuffer> pool = this.stagingPools.get(this.stagingPoolIdx);
        int remaining = pool.size();
        for (int i = 0; i < remaining; i++) {
            Dx12GpuBuffer pooled = pool.pollFirst();
            if (pooled == null) {
                break;
            }
            if (pooled.size() >= size) {
                this.stagingPoolBytes[this.stagingPoolIdx] -= pooled.size();
                return pooled;
            }
            pool.offerLast(pooled);
        }
        return new Dx12GpuBuffer(
            GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, blockSize);
    }

    private void recordUboBytes(long bytes) {
        if (bytes <= 0L) {
            return;
        }
        long next = this.frameUboBytesUsed + bytes;
        this.frameUboBytesUsed = next < this.frameUboBytesUsed ? Long.MAX_VALUE : next;
    }

    private static long roundUpSafe(long value, long alignment) {
        if (alignment <= 1L) {
            return value;
        }
        long rem = alignment - 1L;
        if (value > Long.MAX_VALUE - rem) {
            return Long.MAX_VALUE;
        }
        return roundUp(value, alignment);
    }

    private static long roundUp(long value, long alignment) {
        if ((alignment & (alignment - 1L)) == 0L) {
            return (value + alignment - 1L) & ~(alignment - 1L);
        }
        return (value + alignment - 1L) / alignment * alignment;
    }

    /**
     * Upload a set of CPU buffers into a single GPU-side (DEFAULT heap) buffer:
     * write them into one UPLOAD staging buffer, then one CopyBufferRegion.
     *
     * <p>P54：此路径仅供 {@code uploadGpu}/{@code multiUploadGpu} 使用（MC 未调用），
     * 仍保持每次新建缓冲的简单实现。
     */
    private GpuBufferSlice upload(List<ByteBuffer> data, int usage, long total) {
        if (total == 0) {
            throw new IllegalArgumentException("Cannot upload zero bytes");
        }
        if (Dx12Native.LOG_VERBOSE) {
            checkForNanInfinity(data, "upload");
        }
        Dx12GpuBuffer staging = new Dx12GpuBuffer(
            GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, total);
        this.register(staging);
        try (GpuBufferSlice.MappedView view = staging.map(0, total, false, true)) {
            ByteBuffer dst = view.data();
            for (ByteBuffer buffer : data) {
                dst.put(buffer.duplicate());
            }
        }
        Dx12GpuBuffer gpu = new Dx12GpuBuffer(usage | GpuBuffer.USAGE_COPY_DST, total);
        this.register(gpu);
        this.ensureListOpen.run();  // 帧外上传（资源重载）需先打开命令列表
        Dx12Native.dx12CopyBuffer(this.ctx, staging.handle(), 0, gpu.handle(), 0, total);
        return gpu.slice();
    }

    /** Shared-block variant of {@link #upload}: returns one slice per input buffer. */
    private List<GpuBufferSlice> multiUpload(List<ByteBuffer> data, int usage) {
        long total = 0;
        for (ByteBuffer buffer : data) {
            total += buffer.remaining();
        }
        if (total == 0) {
            return List.of();
        }
        if (Dx12Native.LOG_VERBOSE) {
            checkForNanInfinity(data, "multiUpload");
        }
        Dx12GpuBuffer staging = new Dx12GpuBuffer(
            GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, total);
        this.register(staging);
        try (GpuBufferSlice.MappedView view = staging.map(0, total, false, true)) {
            ByteBuffer dst = view.data();
            for (ByteBuffer buffer : data) {
                dst.put(buffer.duplicate());
            }
        }
        Dx12GpuBuffer gpu = new Dx12GpuBuffer(usage | GpuBuffer.USAGE_COPY_DST, total);
        this.register(gpu);
        this.ensureListOpen.run();  // 帧外上传（资源重载）需先打开命令列表
        Dx12Native.dx12CopyBuffer(this.ctx, staging.handle(), 0, gpu.handle(), 0, total);

        List<GpuBufferSlice> result = new ArrayList<>(data.size());
        long offset = 0;
        for (ByteBuffer buffer : data) {
            long length = buffer.remaining();
            result.add(gpu.slice(offset, length));
            offset += length;
        }
        return result;
    }

    /**
     * 检查所有 input buffers 的 float 值是否含 NaN 或 Infinity。
     * 在上传到 GPU 之前调用，定位污染源。
     *
     * <p>注意：某些合法数据（如 self-test 的 0xFC,0xFD,0xFE,0xFF 字节模式）按
     * float 读恰为 NaN，因此这里仅提示一次，避免逐帧刷屏，也不应阻断上传。
     *
     * <p>P54：该扫描会遍历全部待上传 float，属上传热路径上的纯诊断开销，
     * 现仅在 {@code DX12_LOG_VERBOSE=1} 时执行。
     */
    private static void checkForNanInfinity(List<ByteBuffer> data, String method) {
        if (nanWarned) return;
        for (int bi = 0; bi < data.size(); bi++) {
            ByteBuffer buf = data.get(bi);
            if (buf.remaining() < 4) continue;
            // 使用 FloatBuffer 视图逐 float 检测（不修改原始 buffer position）
            FloatBuffer fb = buf.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            while (fb.hasRemaining()) {
                float v = fb.get();
                if (Float.isNaN(v) || Float.isInfinite(v)) {
                    System.err.printf("[dx12-java] NaN/Inf detected in %s: buffer[%d] floatIdx=%d value=%s (数据未修改；仅提示一次)%n",
                        method, bi, fb.position() - 1,
                        Float.isNaN(v) ? "NaN" : "Infinity");
                    System.err.flush();
                    nanWarned = true;
                    return; // 只报一次
                }
            }
        }
    }

    /** 进程内仅提示一次，避免合法字节模式（如 0xFC..0xFF）被反复误报刷屏。 */
    private static boolean nanWarned = false;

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
        recycleStagingBlocks();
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
        // Rotate the UBO ring buffer：每帧切到下一路，确保不同帧的 uniform 数据不重叠。
        long targetCap = this.uboRingSizer.recordFrameUsage(this.frameUboBytesUsed);
        this.frameUboBytesUsed = 0L;
        this.uboRingIdx = (this.uboRingIdx + 1) % UBO_RING_COUNT;
        this.uboRingOffset = 0L;
        if (this.uboRingCapacities[this.uboRingIdx] != targetCap) {
            try {
                Dx12GpuBuffer replacement = new Dx12GpuBuffer(
                    GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, targetCap);
                Dx12GpuBuffer old = this.uboRing[this.uboRingIdx];
                this.uboRing[this.uboRingIdx] = replacement;
                this.uboRingCapacities[this.uboRingIdx] = targetCap;
                if (old != null) {
                    // 仅登记到新 frame，延迟 FRAMES_IN_FLIGHT 帧并经 native fence-gated 释放。
                    this.register(old);
                }
            } catch (Throwable ignored) {
                // 创建新缓冲失败时保留旧缓冲，确保不会出现 null slot。
            }
        }
    }

    /**
     * P54：把本帧用过的入池 staging 块归还到本路池，并轮转 {@link #stagingPoolIdx}。
     * 本路下一次被取用是在 {@link #STAGING_POOL_COUNT}（=3）帧之后，晚于
     * {@link #FRAMES_IN_FLIGHT}（=2），因此块被复用时 GPU 早已执行完引用它的拷贝命令。
     * 超出 {@link #MAX_POOL_BYTES_PER_POOL} 的块不入池，改登记进本帧延迟释放，避免常驻内存失控。
     */
    private void recycleStagingBlocks() {
        if (this.stagingBlockPooled && this.stagingBlock != null) {
            this.retiredPooledStagingBlocks.add(this.stagingBlock);
        }
        ArrayDeque<Dx12GpuBuffer> pool = this.stagingPools.get(this.stagingPoolIdx);
        long bytes = this.stagingPoolBytes[this.stagingPoolIdx];
        for (Dx12GpuBuffer block : this.retiredPooledStagingBlocks) {
            if (bytes + block.size() <= MAX_POOL_BYTES_PER_POOL) {
                pool.offerLast(block);
                bytes += block.size();
            } else {
                this.frame.add(block);
            }
        }
        this.retiredPooledStagingBlocks.clear();
        this.stagingPoolBytes[this.stagingPoolIdx] = bytes;
        this.stagingBlock = null;
        this.stagingBlockUsed = 0L;
        this.stagingBlockPooled = false;
        this.stagingPoolIdx = (this.stagingPoolIdx + 1) % STAGING_POOL_COUNT;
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
        // P54：池内常驻块与尚未归还的当前块/退役块不在 frames 队列里，需显式释放。
        for (ArrayDeque<Dx12GpuBuffer> pool : this.stagingPools) {
            for (Dx12GpuBuffer buffer : pool) {
                buffer.close();
            }
            pool.clear();
        }
        if (this.stagingBlockPooled && this.stagingBlock != null) {
            this.stagingBlock.close();
        }
        for (Dx12GpuBuffer buffer : this.retiredPooledStagingBlocks) {
            buffer.close();
        }
        this.retiredPooledStagingBlocks.clear();
        this.stagingBlock = null;
        for (int i = 0; i < UBO_RING_COUNT; i++) {
            Dx12GpuBuffer ring = this.uboRing[i];
            if (ring != null) {
                ring.close();
                this.uboRing[i] = null;
            }
            this.uboRingCapacities[i] = 0L;
        }
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] transientMemory.close: done");
        }
    }
}
