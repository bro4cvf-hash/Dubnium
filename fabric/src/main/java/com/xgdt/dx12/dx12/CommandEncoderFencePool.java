package com.xgdt.dx12.dx12;

import com.mojang.renderpearl.api.commands.GpuFence;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Pooled {@link GpuFence} implementation with bounded waits and rate-limited warnings,
 * extracted from {@link Dx12CommandEncoderBackend}.
 */
@Environment(EnvType.CLIENT)
final class CommandEncoderFencePool {
    // P61/W10: cap fence waits to prevent indefinite hangs on unsignaled or stalled GPU fences.
    private static final long MAX_FENCE_WAIT_MS = 5_000L;
    private static final int FENCE_POOL_CAPACITY = 16;
    private static long gLastFenceWarnMs = 0L;

    private final Dx12CommandEncoderBackend owner;
    private final PooledFence[] fencePool = new PooledFence[FENCE_POOL_CAPACITY];
    private int fencePoolSize = 0;

    CommandEncoderFencePool(Dx12CommandEncoderBackend owner) {
        this.owner = owner;
    }

    GpuFence acquire(long target) {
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

    private void release(PooledFence fence) {
        synchronized (this.fencePool) {
            if (!fence.pooled && this.fencePoolSize < FENCE_POOL_CAPACITY) {
                fence.pooled = true;
                this.fencePool[this.fencePoolSize++] = fence;
            }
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
            long ctxHandle = CommandEncoderFencePool.this.owner.ctx;
            if (timeoutMs > 0L && CommandEncoderFencePool.this.owner.pendingSubmit) {
                CommandEncoderFencePool.this.owner.settlePendingSubmit();
            }
            long latestSubmitted = Dx12Native.dx12GetFenceValue(ctxHandle);
            long waitTarget = this.target;
            if (waitTarget > latestSubmitted) {
                if (CommandEncoderFencePool.this.owner.pendingSubmit
                    || CommandEncoderFencePool.this.owner.listOpen) {
                    if (timeoutMs <= 0L) {
                        // Non-blocking poll while async submit is still in flight or list is open.
                        return false;
                    }
                    warnFenceRateLimited("[dx12] [W11] createFence await clamped unsubmitted target="
                        + waitTarget + " to latestSubmitted=" + latestSubmitted
                        + " (pendingSubmit=" + CommandEncoderFencePool.this.owner.pendingSubmit
                        + ", listOpen=" + CommandEncoderFencePool.this.owner.listOpen + ")");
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
            CommandEncoderFencePool.this.release(this);
        }
    }
}
