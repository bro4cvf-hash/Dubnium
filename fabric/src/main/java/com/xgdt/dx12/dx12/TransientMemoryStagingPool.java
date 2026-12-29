package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * P54：4 路 UPLOAD staging 块池（匹配 {@code kCommandRingSize = 4}）。
 */
@Environment(EnvType.CLIENT)
final class TransientMemoryStagingPool {
    /** P54：staging 块的基准大小（对齐官方 TransientBlockAllocator 的 512KB）。 */
    static final long STAGING_BLOCK_SIZE = 512L * 1024L;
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
    static final long MIN_BLOCK_ALIGNMENT = 512L;

    // P54：staging 块池（UPLOAD heap，主机可见）。
    // 早期实现每帧 rotate() 都把 stagingBlock 置空 → 下一帧首次上传必然
    // new Dx12GpuBuffer → 每帧至少一次 CreateCommittedResource（P53 采样中
    // dx12CreateBuffer 仍占 ~9%）。改为 3 路块池轮转：帧 N 用完的块归还到 P[N%3]，
    // 该池最早在帧 N+4 才再次被取用，天然保证「块被复用时 GPU 早已执行完帧 N 的
    // 拷贝」（4 == kCommandRingSize，> FRAMES_IN_FLIGHT=2，与 native 4 槽命令环一致）。
    private static final int STAGING_POOL_COUNT = 4;
    /** 单路池常驻字节上限：超出者不入池，改走 frame 生命周期延迟释放，防止常驻内存失控。 */
    private static final long MAX_POOL_BYTES_PER_POOL = 12L * 1024L * 1024L;
    /** 超过该大小的单次上传块不入池，避免个别超大上传把常驻内存抬上去。 */
    private static final long MAX_POOLED_BLOCK_SIZE = 8L * 1024L * 1024L;

    private final List<ArrayDeque<Dx12GpuBuffer>> stagingPools = List.of(
        new ArrayDeque<>(), new ArrayDeque<>(), new ArrayDeque<>(), new ArrayDeque<>());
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
     * 那一块；一帧内若上传量超过单块容量会出现多块，其余块暂存于此，待 {@link #recycle(List)}
     * 一并归还池（超大块在分配时已登记进 frame，无需在此跟踪）。
     */
    private final List<Dx12GpuBuffer> retiredPooledStagingBlocks = new ArrayList<>();

    Dx12GpuBuffer currentBlock() {
        return this.stagingBlock;
    }

    /**
     * P54：在本帧 staging 块内按 {@code alignment}（至少
     * {@link #MIN_BLOCK_ALIGNMENT}）bump 分配 {@code size} 字节，返回块内偏移。
     * 当前块放不下时把旧块暂存起来、再取一块新的。新块优先复用本路池中的空闲块，
     * 池空（或块过小）才新建；超大块不入池，登记进本帧随 frame 生命周期释放。
     */
    long allocateInStagingBlock(long size, long alignment, Consumer<Dx12GpuBuffer> register) {
        return allocateInStagingBlock(size, alignment, false, register);
    }

    long allocateInStagingBlock(long size, long alignment, boolean bufferOnly,
        Consumer<Dx12GpuBuffer> register) {
        long minAlign = bufferOnly ? TransientMemoryUboRing.UNIFORM_BLOCK_ALIGNMENT : MIN_BLOCK_ALIGNMENT;
        long align = Math.max(minAlign, alignment);
        if (this.stagingBlock == null) {
            this.stagingBlock = acquireStagingBlock(size, align, register);
        }
        long offset = roundUp(this.stagingBlockUsed, align);
        if (offset + size > this.stagingBlock.size()) {
            // 当前块写满：入池块暂存待 rotate 归还，超大块已登记 frame，均无需在此 close。
            if (this.stagingBlockPooled) {
                this.retiredPooledStagingBlocks.add(this.stagingBlock);
            }
            this.stagingBlock = acquireStagingBlock(size, align, register);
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
     *   <li>更大：不入池，新建后登记进本帧，随 frame 在 {@link Dx12TransientMemory#FRAMES_IN_FLIGHT} 帧后释放。</li>
     * </ul>
     */
    private Dx12GpuBuffer acquireStagingBlock(long size, long align,
        Consumer<Dx12GpuBuffer> register) {
        long blockSize = Math.max(STAGING_BLOCK_SIZE, roundUp(size, align));
        if (blockSize > MAX_POOLED_BLOCK_SIZE) {
            this.stagingBlockPooled = false;
            Dx12GpuBuffer big = new Dx12GpuBuffer(
                GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, blockSize);
            register.accept(big);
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

    /**
     * P54：把本帧用过的入池 staging 块归还到本路池，并轮转 {@link #stagingPoolIdx}。
     * 本路下一次被取用是在 {@link #STAGING_POOL_COUNT}（=4）帧之后，晚于
     * {@link Dx12TransientMemory#FRAMES_IN_FLIGHT}（=2），因此块被复用时 GPU 早已执行完引用它的拷贝命令。
     * 超出 {@link #MAX_POOL_BYTES_PER_POOL} 的块不入池，改登记进本帧延迟释放，避免常驻内存失控。
     */
    void recycle(List<Dx12GpuBuffer> currentFrame) {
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
                currentFrame.add(block);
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
    }

    static long roundUp(long value, long alignment) {
        if ((alignment & (alignment - 1L)) == 0L) {
            return (value + alignment - 1L) & ~(alignment - 1L);
        }
        return (value + alignment - 1L) / alignment * alignment;
    }
}
