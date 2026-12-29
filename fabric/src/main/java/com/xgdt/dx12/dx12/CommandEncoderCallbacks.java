package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Deferred readback callback queue and screenshot row-flip helper
 * extracted from {@link Dx12CommandEncoderBackend}.
 */
@Environment(EnvType.CLIENT)
final class CommandEncoderCallbacks {
    private static final class PendingCallback {
        final Runnable runnable;
        long targetQueueFence;
        boolean submitted;

        PendingCallback(Runnable runnable) {
            this.runnable = runnable;
        }
    }

    /**
     * 读回回调（截图用）延迟执行队列。{@code targetQueueFence} 为该回调对应拷贝命令列表
     * **实际提交后**所 signal 的队列 fence 值；入队时尚未提交，因此初始为 {@code 0L}、
     * {@code submitted=false}，绝不能在入队时抓取上一次提交的 fence 值。
     */
    private final List<PendingCallback> pendingCallbacks = new ArrayList<>();
    private final long ctx;

    CommandEncoderCallbacks(long ctx) {
        this.ctx = ctx;
    }

    boolean isEmpty() {
        return this.pendingCallbacks.isEmpty();
    }

    void enqueueReadbackCallback(GpuBuffer destination, long offset, int width, int height,
        int blockSize, Runnable callback) {
        // D3D12 的 CopyTextureRegion 输出是「自顶向下」的行序（第 0 行 = 屏幕顶部），
        // 而 MC 的截图代码沿用 GL 习惯会再翻一次 Y（setPixelABGR(..., height-y-1, ...)），
        // 结果截图上下颠倒。这里在回调前把读回缓冲的行序翻成自底向上，抵消那次翻转。
        Runnable deferred = () -> {
            flipReadbackRows(destination, offset, width, height, blockSize);
            callback.run();
        };
        this.pendingCallbacks.add(new PendingCallback(deferred));
    }

    /**
     * 将当前队列中所有尚未标记提交的回调标记为已提交；若同步 submit 已返回确切
     * queue fence 值（{@code > 0L}），一并绑定。异步 submit 传 {@code 0L}，等
     * {@link Dx12CommandEncoderBackend#settlePendingSubmit()} 完成握手后再补绑真实 fence 值。
     */
    void markSubmitted(long submittedFence) {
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
    void assignSubmittedFences(long submittedFence) {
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
     */
    void flushDeferred() {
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
    void drainOnClose() {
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
}
