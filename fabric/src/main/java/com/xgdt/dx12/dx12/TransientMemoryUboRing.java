package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.util.function.Consumer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * 4-slot UPLOAD ring buffer for {@link Dx12TransientMemory#allocateGpuMapped},
 * matching native {@code kCommandRingSize = 4} with dynamic PoT resize hysteresis.
 */
@Environment(EnvType.CLIENT)
final class TransientMemoryUboRing {
    /** allocateGpuMapped ring buffer 路数（对齐 native kCommandRingSize=4，防止 4 帧飞行覆盖）。 */
    static final int UBO_RING_COUNT = 4;
    /** 仅 buffer-to-buffer 上传使用的最小对齐（D3D12 CBV 要求 256B）。 */
    static final long UNIFORM_BLOCK_ALIGNMENT = 256L;

    // allocateGpuMapped ring buffer（每路独立记录容量，便于 rotate() 懒替换）
    private final Dx12GpuBuffer[] uboRing = new Dx12GpuBuffer[UBO_RING_COUNT];
    private final long[] uboRingCapacities = new long[UBO_RING_COUNT];
    private final Dx12TransientMemory.UboRingSizer uboRingSizer = new Dx12TransientMemory.UboRingSizer();
    /** 本帧 allocateGpuMapped 累计字节数（含 ring 分配与 overflow/oversized 分配）。 */
    private long frameUboBytesUsed = 0L;
    /** 当前正在写入的 ring buffer 路索引。 */
    private int uboRingIdx = 0;
    /** 当前路的已用字节数（从 0 开始单调递增；每帧固定独占 1 路，超出后回退独立缓冲）。 */
    private long uboRingOffset = 0L;

    TransientMemoryUboRing() {
        // 预分配 4 路 UPLOAD 缓冲（对齐 native kCommandRingSize=4）
        // 由 Dx12TransientMemory 自身持有，仅在 close() 或被更大缓冲替换延迟释放时 close。
        long initialUboCapacity = uboRingSizer.currentCapacity();
        for (int i = 0; i < UBO_RING_COUNT; i++) {
            uboRing[i] = new Dx12GpuBuffer(
                GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, initialUboCapacity);
            uboRingCapacities[i] = initialUboCapacity;
        }
    }

    GpuBufferSlice.MappedView allocate(long size, long alignment,
        @GpuBuffer.Usage int usage, Consumer<Dx12GpuBuffer> register) {
        // 镜像 VulkanTransientMemory.allocateGpuMapped：在 ring buffer 当前路中分配，
        // 超过 BLOCK_SIZE 时自动切换到下一路（rotate）。
        long align = Math.max(UNIFORM_BLOCK_ALIGNMENT, alignment);
        long slotCap = uboRingCapacities[uboRingIdx];
        if (size > slotCap) {
            recordUboBytes(size);
            Dx12GpuBuffer big = new Dx12GpuBuffer(
                usage | GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, size);
            register.accept(big);
            return big.map(0L, size, false, true);
        }
        long alignedOffset = roundUpSafe(uboRingOffset, align);
        if (alignedOffset > slotCap || size > slotCap - alignedOffset) {
            // 每帧独占 1 路 ring（4 路 == kCommandRingSize），不可在帧内推进 uboRingIdx，
            // 否则下一帧 rotate() 会提前复用仍在 GPU 上飞行的路；超出时回退独立 frame 登记缓冲。
            recordUboBytes(size);
            Dx12GpuBuffer overflow = new Dx12GpuBuffer(
                usage | GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, size);
            register.accept(overflow);
            return overflow.map(0L, size, false, true);
        }
        Dx12GpuBuffer buf = uboRing[uboRingIdx];
        long nextOffset = alignedOffset + size;
        recordUboBytes(nextOffset - uboRingOffset);
        uboRingOffset = nextOffset;
        return buf.map(alignedOffset, size, false, true);
    }

    void rotate(Consumer<Dx12GpuBuffer> register) {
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
                    register.accept(old);
                }
            } catch (Throwable ignored) {
                // 创建新缓冲失败时保留旧缓冲，确保不会出现 null slot。
            }
        }
    }

    void close() {
        for (int i = 0; i < UBO_RING_COUNT; i++) {
            Dx12GpuBuffer ring = this.uboRing[i];
            if (ring != null) {
                ring.close();
                this.uboRing[i] = null;
            }
            this.uboRingCapacities[i] = 0L;
        }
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
        return TransientMemoryStagingPool.roundUp(value, alignment);
    }
}
