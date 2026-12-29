package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Staging and direct-GPU upload helpers extracted from {@link Dx12TransientMemory}.
 */
@Environment(EnvType.CLIENT)
final class TransientMemoryUploader {
    /** 仅对 >= 64 KiB 的直接 off-heap 拷贝启用后台分块拷贝。 */
    private static final long BG_COPY_THRESHOLD_BYTES = 64L * 1024L;
    /** 进程内仅提示一次，避免合法字节模式（如 0xFC..0xFF）被反复误报刷屏。 */
    private static boolean nanWarned = false;

    private TransientMemoryUploader() {}

    static GpuBufferSlice uploadBufferStaging(TransientMemoryStagingPool stagingPool,
        BackgroundVertexCopy backgroundCopy, ByteBuffer data, Consumer<Dx12GpuBuffer> register) {
        int total = data.remaining();
        if (total == 0) {
            throw new IllegalArgumentException("Cannot upload zero bytes");
        }
        long offset = stagingPool.allocateInStagingBlock(total,
            TransientMemoryUboRing.UNIFORM_BLOCK_ALIGNMENT, true, register);
        Dx12GpuBuffer block = stagingPool.currentBlock();
        if (total >= BG_COPY_THRESHOLD_BYTES && data.isDirect() && BackgroundVertexCopy.isEnabled()) {
            try {
                try (GpuBufferSlice.MappedView view = block.map(offset, total, false, true)) {
                    backgroundCopy.copyBytes(data, view.data());
                    return block.slice(offset, total);
                }
            } catch (Throwable ignored) {
                // Fall back to inline copy on any error.
            }
        }
        if (!block.tryWriteDirect(offset, data)) {
            try (GpuBufferSlice.MappedView view = block.map(offset, total, false, true)) {
                ByteBuffer dst = view.data();
                int srcPos = data.position();
                dst.put(dst.position(), data, srcPos, total);
                data.position(srcPos + total);
            }
        }
        return block.slice(offset, total);
    }

    static GpuBufferSlice uploadStaging(TransientMemoryStagingPool stagingPool,
        BackgroundVertexCopy backgroundCopy, List<ByteBuffer> data, long alignment,
        Consumer<Dx12GpuBuffer> register) {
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
        long offset = stagingPool.allocateInStagingBlock(total, alignment, register);
        Dx12GpuBuffer block = stagingPool.currentBlock();
        if (total >= BG_COPY_THRESHOLD_BYTES && BackgroundVertexCopy.isEnabled()) {
            try {
                try (GpuBufferSlice.MappedView view = block.map(offset, total, false, true)) {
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
                                backgroundCopy.add(srcAddr, dstBase + dstOff, len);
                                dstOff += len;
                                queuedAny = true;
                            }
                            if (queuedAny) {
                                backgroundCopy.dispatch();
                                backgroundCopy.finish();
                                return block.slice(offset, total);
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
            if (!block.tryWriteDirect(writeOff, buffer)) {
                allDirect = false;
                break;
            }
            // Preserve caller ByteBuffer position to match uploadStaging's previous semantics.
            buffer.position(savedPos);
            writeOff += len;
        }
        if (!allDirect) {
            try (GpuBufferSlice.MappedView view = block.map(offset, total, false, true)) {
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
        return block.slice(offset, total);
    }

    static List<GpuBufferSlice> multiUploadStaging(TransientMemoryStagingPool stagingPool,
        List<ByteBuffer> data, long alignment, Consumer<Dx12GpuBuffer> register) {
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
            long offset = stagingPool.allocateInStagingBlock(length, alignment, register);
            Dx12GpuBuffer block = stagingPool.currentBlock();
            if (length > 0) {
                int savedPos = buffer.position();
                if (block.tryWriteDirect(offset, buffer)) {
                    buffer.position(savedPos);
                } else {
                    try (GpuBufferSlice.MappedView view = block.map(offset, length, false, true)) {
                        ByteBuffer dst = view.data();
                        dst.put(dst.position(), buffer, savedPos, length);
                    }
                }
            }
            result.add(block.slice(offset, length));
        }
        return result;
    }

    /**
     * Upload a set of CPU buffers into a single GPU-side (DEFAULT heap) buffer:
     * write them into one UPLOAD staging buffer, then one CopyBufferRegion.
     *
     * <p>P54：此路径仅供 {@code uploadGpu}/{@code multiUploadGpu} 使用（MC 未调用），
     * 仍保持每次新建缓冲的简单实现。
     */
    static GpuBufferSlice upload(long ctx, Runnable ensureListOpen, List<ByteBuffer> data,
        int usage, long total, Consumer<Dx12GpuBuffer> register) {
        if (total == 0) {
            throw new IllegalArgumentException("Cannot upload zero bytes");
        }
        if (Dx12Native.LOG_VERBOSE) {
            checkForNanInfinity(data, "upload");
        }
        Dx12GpuBuffer staging = new Dx12GpuBuffer(
            GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, total);
        register.accept(staging);
        try (GpuBufferSlice.MappedView view = staging.map(0, total, false, true)) {
            ByteBuffer dst = view.data();
            for (ByteBuffer buffer : data) {
                dst.put(buffer.duplicate());
            }
        }
        Dx12GpuBuffer gpu = new Dx12GpuBuffer(usage | GpuBuffer.USAGE_COPY_DST, total);
        register.accept(gpu);
        ensureListOpen.run();  // 帧外上传（资源重载）需先打开命令列表
        Dx12Native.dx12CopyBuffer(ctx, staging.handle(), 0, gpu.handle(), 0, total);
        return gpu.slice();
    }

    /** Shared-block variant of {@link #upload}: returns one slice per input buffer. */
    static List<GpuBufferSlice> multiUpload(long ctx, Runnable ensureListOpen,
        List<ByteBuffer> data, int usage, Consumer<Dx12GpuBuffer> register) {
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
        register.accept(staging);
        try (GpuBufferSlice.MappedView view = staging.map(0, total, false, true)) {
            ByteBuffer dst = view.data();
            for (ByteBuffer buffer : data) {
                dst.put(buffer.duplicate());
            }
        }
        Dx12GpuBuffer gpu = new Dx12GpuBuffer(usage | GpuBuffer.USAGE_COPY_DST, total);
        register.accept(gpu);
        ensureListOpen.run();  // 帧外上传（资源重载）需先打开命令列表
        Dx12Native.dx12CopyBuffer(ctx, staging.handle(), 0, gpu.handle(), 0, total);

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
}
