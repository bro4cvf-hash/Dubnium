package com.xgdt.dx12.dx12;

import com.xgdt.dx12.config.Dx12Config;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.lwjgl.system.MemoryUtil;

/**
 * Background chunked vertex/staging copy helper (Polydium port).
 *
 * <p>Splits large off-heap copies into {@value #CHUNK_BYTES}-byte chunks and
 * dispatches them to a dedicated {@link Thread#MAX_PRIORITY} daemon thread
 * started lazily on the first non-skipped batch. When the smoothed frame time
 * EMA drops below {@value #SKIP_WAKE_THRESHOLD_NANOS} ns (250 µs), waking the
 * worker is skipped and chunks are copied inline in {@link #finish()} to avoid
 * thread wake jitter at very high frame rates.
 */
public final class BackgroundVertexCopy {
    public static final int CHUNK_BYTES = 32768;
    public static final int SMOOTHING_SHIFT = 4;
    public static final long SKIP_WAKE_THRESHOLD_NANOS = 250_000L;

    static final int IDLE = 0;
    static final int QUEUED = 1;
    static final int RUNNING = 2;

    private static final int INITIAL_CAPACITY = 16;

    @FunctionalInterface
    public interface MemoryCopy {
        void copy(long srcAddr, long dstAddr, long size);
    }

    private final MemoryCopy copier;
    private final AtomicInteger state = new AtomicInteger(IDLE);
    private final AtomicInteger next = new AtomicInteger(0);
    private final Object threadLock = new Object();

    private long[] sources = new long[INITIAL_CAPACITY];
    private long[] targets = new long[INITIAL_CAPACITY];
    private long[] sizes = new long[INITIAL_CAPACITY];
    private volatile int count = 0;

    private volatile long averageFrameNanos = 0L;
    private volatile boolean shutdown = false;
    private volatile Throwable lastError = null;
    private volatile boolean lastDispatchWokeWorker = false;
    private Thread workerThread;

    public BackgroundVertexCopy() {
        this(MemoryUtil::memCopy);
    }

    public BackgroundVertexCopy(MemoryCopy copier) {
        if (copier == null) {
            throw new IllegalArgumentException("copier must not be null");
        }
        this.copier = copier;
    }

    public static boolean isEnabled() {
        try {
            Dx12Config cfg = Dx12Config.getInstance();
            return cfg != null && cfg.isBackgroundVertexCopy();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Updates the exponential moving average of frame duration using:
     * {@code averageFrameNanos += (frameNanos - averageFrameNanos) >> 4}.
     */
    public void recordFrameNanos(long frameNanos) {
        long sample = Math.max(0L, frameNanos);
        long avg = this.averageFrameNanos;
        this.averageFrameNanos = avg + ((sample - avg) >> SMOOTHING_SHIFT);
    }

    public long averageFrameNanos() {
        return this.averageFrameNanos;
    }

    public boolean shouldSkipWake() {
        return this.averageFrameNanos < SKIP_WAKE_THRESHOLD_NANOS;
    }

    int chunkCount() {
        return this.count;
    }

    int state() {
        return this.state.get();
    }

    boolean lastDispatchWokeWorker() {
        return this.lastDispatchWokeWorker;
    }

    boolean hasStartedWorker() {
        synchronized (this.threadLock) {
            return this.workerThread != null;
        }
    }

    /**
     * Queues a copy range, splitting it into chunks of at most {@link #CHUNK_BYTES} bytes.
     * Must only be called from the producer thread when no batch is currently in flight.
     */
    public void add(long srcAddr, long dstAddr, long size) {
        if (size <= 0L) {
            return;
        }
        long offset = 0L;
        while (offset < size) {
            long len = Math.min(CHUNK_BYTES, size - offset);
            ensureCapacity(this.count + 1);
            int idx = this.count;
            this.sources[idx] = srcAddr + offset;
            this.targets[idx] = dstAddr + offset;
            this.sizes[idx] = len;
            this.count = idx + 1;
            offset += len;
        }
    }

    /**
     * Publishes queued chunks. Unparks the lazy daemon worker unless the EMA
     * frame time is below {@link #SKIP_WAKE_THRESHOLD_NANOS} (or shutdown was requested).
     */
    public boolean dispatch() {
        if (this.count == 0) {
            this.lastDispatchWokeWorker = false;
            return false;
        }
        this.next.set(0);
        this.lastError = null;
        if (this.shutdown || shouldSkipWake()) {
            this.lastDispatchWokeWorker = false;
            return false;
        }
        ensureWorkerStarted();
        this.state.set(QUEUED);
        Thread t;
        synchronized (this.threadLock) {
            t = this.workerThread;
        }
        if (t != null) {
            LockSupport.unpark(t);
            this.lastDispatchWokeWorker = true;
            return true;
        }
        this.state.set(IDLE);
        this.lastDispatchWokeWorker = false;
        return false;
    }

    /**
     * Steals any remaining chunks inline and waits until the worker thread
     * finishes executing its active chunk (if any).
     */
    public void finish() {
        if (this.state.compareAndSet(QUEUED, RUNNING)) {
            try {
                drainChunks();
            } finally {
                this.state.set(IDLE);
            }
        } else {
            drainChunks();
            while (this.state.get() == RUNNING) {
                Thread.onSpinWait();
            }
        }
        this.count = 0;
        this.next.set(0);
        Throwable err = this.lastError;
        this.lastError = null;
        if (err != null) {
            if (err instanceof RuntimeException re) {
                throw re;
            }
            if (err instanceof Error e) {
                throw e;
            }
            throw new RuntimeException("BackgroundVertexCopy worker failed", err);
        }
    }

    /**
     * Convenience helper that copies all remaining bytes from {@code src} to {@code dst}.
     * Uses chunked background dispatch when both buffers are direct; falls back to
     * {@link ByteBuffer#put} otherwise.
     */
    public void copyBytes(ByteBuffer src, ByteBuffer dst) {
        int len = src.remaining();
        if (len <= 0) {
            return;
        }
        if (dst.remaining() < len) {
            throw new IllegalArgumentException("Destination remaining < source remaining");
        }
        int srcPos = src.position();
        int dstPos = dst.position();
        if (src.isDirect() && dst.isDirect()) {
            long srcAddr = MemoryUtil.memAddress(src);
            long dstAddr = MemoryUtil.memAddress(dst);
            add(srcAddr, dstAddr, len);
            dispatch();
            finish();
        } else {
            dst.put(dstPos, src, srcPos, len);
        }
        src.position(srcPos + len);
        dst.position(dstPos + len);
    }

    public void shutdown() {
        this.shutdown = true;
        Thread t;
        synchronized (this.threadLock) {
            t = this.workerThread;
            this.workerThread = null;
        }
        if (t != null) {
            LockSupport.unpark(t);
            try {
                t.join(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void ensureCapacity(int needed) {
        int cur = this.sources.length;
        if (needed <= cur) {
            return;
        }
        int nextCap = cur;
        while (nextCap < needed) {
            nextCap <<= 1;
        }
        this.sources = Arrays.copyOf(this.sources, nextCap);
        this.targets = Arrays.copyOf(this.targets, nextCap);
        this.sizes = Arrays.copyOf(this.sizes, nextCap);
    }

    private void ensureWorkerStarted() {
        synchronized (this.threadLock) {
            if (this.shutdown || this.workerThread != null) {
                return;
            }
            Thread t = new Thread(this::workerLoop, "DX12 Vertex Copy");
            t.setDaemon(true);
            t.setPriority(Thread.MAX_PRIORITY);
            this.workerThread = t;
            t.start();
        }
    }

    private void workerLoop() {
        while (!this.shutdown) {
            if (this.state.compareAndSet(QUEUED, RUNNING)) {
                try {
                    drainChunks();
                } catch (Throwable t) {
                    this.lastError = t;
                } finally {
                    this.state.set(IDLE);
                }
            } else {
                LockSupport.park(this);
            }
        }
    }

    private void drainChunks() {
        int total = this.count;
        while (true) {
            int idx = this.next.getAndIncrement();
            if (idx >= total) {
                return;
            }
            this.copier.copy(this.sources[idx], this.targets[idx], this.sizes[idx]);
        }
    }
}
