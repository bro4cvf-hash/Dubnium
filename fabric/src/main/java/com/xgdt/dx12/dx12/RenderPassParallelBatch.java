package com.xgdt.dx12.dx12;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Parallel and single-partition D3D12 bundle recording and replay
 * extracted from {@link Dx12RenderPassBackend}.
 */
@Environment(EnvType.CLIENT)
final class RenderPassParallelBatch {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");
    private static volatile boolean gLoggedSingleBundleError = false;
    private static final long ASYNC_SPIN_NS = resolveAsyncSpinNs();
    static final int SERIAL_BUNDLE_MAX_DRAWS = 2048;
    static final int BUNDLE_MODE = parseBundleMode();
    private static final ParallelBundleTask[] EMPTY_TASKS = new ParallelBundleTask[0];

    private long[] batchBundles = RenderPassBatchScratch.EMPTY_LONG;
    private final AtomicBoolean batchFailed = new AtomicBoolean();
    private final AtomicInteger batchRemaining = new AtomicInteger();
    private final Object batchWaitLock = new Object();
    private ParallelBundleTask[] batchTasks = EMPTY_TASKS;

    private long pbAlloc, pbPool, pbFrameValue, pbPipelineHandle;
    private int pbFrameSlot, pbBc, pbSlotsNeeded;
    private boolean pbUseDepth, pbSharedDesc;
    private int[] pbBType, pbIdxType, pbIdxCount, pbFirstIdx, pbBaseVert, pbVbSlot, pbVbStride;
    private long[] pbBBuf, pbBOff, pbBLen, pbBView, pbIdxBuf, pbVbBuf, pbVbOff;

    private static long resolveAsyncSpinNs() {
        String s = System.getProperty("dx12.asyncSpinUs");
        if (s == null || s.isBlank()) {
            return 200_000L;
        }
        try {
            long us = Long.parseLong(s.trim());
            if (us < 0L) us = 0L;
            else if (us > 2_000L) us = 2_000L;
            return us * 1_000L;
        } catch (NumberFormatException ignored) {
            return 200_000L;
        }
    }

    private static int parseBundleMode() {
        String raw = System.getenv("DX12_BUNDLE_MODE");
        if (raw == null || raw.isBlank()) {
            raw = System.getProperty("dx12.bundleMode");
        }
        if (raw == null) {
            return 0;
        }
        raw = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (raw.equals("serial") || raw.equals("1")) return 1;
        if (raw.equals("parallel") || raw.equals("0")) return -1;
        return 0;
    }

    private void runParallelBundlePartition(int worker, int start, int end) {
        final long[] bundles = this.batchBundles;
        final AtomicBoolean failed = this.batchFailed;
        try {
            if (failed.get() || end - start <= 0) {
                return;
            }
            int count = end - start;
            int base = Dx12Native.dx12AsyncDescriptorAllocate(this.pbAlloc, this.pbFrameSlot,
                worker, this.pbSlotsNeeded);
            if (base < 0
                || !Dx12Native.dx12AsyncBundleBegin(this.pbPool, worker, this.pbFrameSlot, this.pbFrameValue)
                || !Dx12Native.dx12AsyncBundleSetPipelineState(this.pbPool, worker, this.pbPipelineHandle, this.pbUseDepth)
                || !(this.pbSharedDesc
                    ? Dx12Native.dx12AsyncBundleRecordPartitionShared(
                        this.pbAlloc, this.pbPool, worker, base, this.pbBc, start, count,
                        this.pbBType, this.pbBBuf, this.pbBOff, this.pbBLen, this.pbBView,
                        this.pbIdxBuf, this.pbIdxType, this.pbIdxCount, this.pbFirstIdx, this.pbBaseVert,
                        this.pbVbSlot, this.pbVbBuf, this.pbVbOff, this.pbVbStride)
                    : Dx12Native.dx12AsyncBundleRecordPartition(
                        this.pbAlloc, this.pbPool, worker, base, this.pbBc, start, count,
                        this.pbBType, this.pbBBuf, this.pbBOff, this.pbBLen, this.pbBView,
                        this.pbIdxBuf, this.pbIdxType, this.pbIdxCount, this.pbFirstIdx, this.pbBaseVert,
                        this.pbVbSlot, this.pbVbBuf, this.pbVbOff, this.pbVbStride))) {
                failed.set(true);
                return;
            }
            bundles[worker] = Dx12Native.dx12AsyncBundleEnd(this.pbPool, worker);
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
            final AtomicInteger remaining = RenderPassParallelBatch.this.batchRemaining;
            final Object waitLock = RenderPassParallelBatch.this.batchWaitLock;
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

    boolean recordAndExecute(Dx12RenderPassBackend pass, Dx12AsyncContext async,
        RenderPassBatchScratch s, Dx12CompiledRenderPipeline pl,
        int[] bType, int bc, int n, boolean blockUniform, boolean srvUniform,
        long profP0) {
        if (!srvUniform) {
            if (Dx12Native.PROF) {
                Dx12RenderPassBackend.gProfSrvVaryFallbacks++;
            }
            return false;
        }
        for (int j = 0; j < bc; j++) {
            if (bType[j] != 0) {
                s.texViewSet.add(s.batchBView[j]);
            }
        }
        final long ctx = pass.ctx();
        final int frameSlot = async.frameSlot(ctx);
        final long frameValue = async.frameValue(ctx);
        if (frameSlot < 0 || frameValue < 0) {
            return false;
        }
        final long profP1 = Dx12Native.PROF ? System.nanoTime() : 0L;
        if (profP1 != 0L) Dx12RenderPassBackend.gProfBuildNs += profP1 - profP0;
        if (!Dx12Native.dx12AsyncPrepareCBVBuffers(ctx, s.cbvVbSet.toExactArray())
            || !Dx12Native.dx12AsyncPrepareIndexBuffers(ctx, s.indexBufSet.toExactArray())
            || !Dx12Native.dx12AsyncPrepareTextureViews(ctx, s.texViewSet.toExactArray())) {
            return false;
        }
        final long profP2 = Dx12Native.PROF ? System.nanoTime() : 0L;
        if (profP2 != 0L) Dx12RenderPassBackend.gProfPrepareNs += profP2 - profP1;

        final long pool = async.bundlePool();
        final long alloc = async.descriptorAlloc();
        final long pipelineHandle = pl.handle();
        final boolean useDepth = pass.hasDepth() && pl.hasDepthStencilState();
        int srvCount = 0;
        for (int j = 0; j < bc; j++) {
            if (bType[j] != 0) srvCount++;
        }
        final int slotsNeeded = Math.max(1, srvCount);
        final boolean singleBundle = BUNDLE_MODE > 0
            || (BUNDLE_MODE == 0 && n <= SERIAL_BUNDLE_MAX_DRAWS && slotsNeeded <= 2048);
        if (Dx12Native.PROF) {
            Dx12RenderPassBackend.gProfBatches++;
            if (blockUniform) Dx12RenderPassBackend.gProfSharedDescBatches++;
            if (singleBundle) Dx12RenderPassBackend.gProfSingleBundles++;
            Dx12RenderPassBackend.gProfSlotsTotal += slotsNeeded;
        }
        int workerCount = singleBundle ? 1
            : (n >= 2 ? Math.max(1, Math.min(async.workerCount(), Math.max(2, n / 512))) : 1);
        if (workerCount == 1) {
            if (trySingleBundle(pass, ctx, pool, alloc, frameSlot, frameValue, pipelineHandle,
                useDepth, blockUniform, bc, n, slotsNeeded, bType, s, profP2)) {
                return true;
            }
            workerCount = n >= 2
                ? Math.max(1, Math.min(async.workerCount(), Math.max(2, n / 512)))
                : Math.max(2, Math.min(async.workerCount(), n));
        }
        return executeParallel(pass, ctx, async, pool, alloc, frameSlot, frameValue, pipelineHandle,
            useDepth, blockUniform, bc, n, slotsNeeded, workerCount, bType, s, profP2);
    }

    private boolean trySingleBundle(Dx12RenderPassBackend pass, long ctx, long pool, long alloc,
        int frameSlot, long frameValue, long pipelineHandle, boolean useDepth,
        boolean blockUniform, int bc, int n, int slotsNeeded, int[] bType,
        RenderPassBatchScratch s, long profP2) {
        long bundle = 0;
        boolean ok = false;
        Throwable singleErr = null;
        try {
            final int base = Dx12Native.dx12AsyncDescriptorAllocate(alloc, frameSlot, 0, slotsNeeded);
            ok = base >= 0
                && Dx12Native.dx12AsyncBundleBegin(pool, 0, frameSlot, frameValue)
                && Dx12Native.dx12AsyncBundleSetPipelineState(pool, 0, pipelineHandle, useDepth)
                && (blockUniform
                    ? Dx12Native.dx12AsyncBundleRecordPartitionShared(alloc, pool, 0, base, bc, 0, n,
                        bType, s.batchBBuf, s.batchBOff, s.batchBLen, s.batchBView,
                        s.batchIdxBuf, s.batchIdxType, s.batchIdxCount, s.batchFirstIdx, s.batchBaseVert,
                        s.batchVbSlot, s.batchVbBuf, s.batchVbOff, s.batchVbStride)
                    : Dx12Native.dx12AsyncBundleRecordPartition(alloc, pool, 0, base, bc, 0, n,
                        bType, s.batchBBuf, s.batchBOff, s.batchBLen, s.batchBView,
                        s.batchIdxBuf, s.batchIdxType, s.batchIdxCount, s.batchFirstIdx, s.batchBaseVert,
                        s.batchVbSlot, s.batchVbBuf, s.batchVbOff, s.batchVbStride));
            if (ok) {
                bundle = Dx12Native.dx12AsyncBundleEnd(pool, 0);
            }
        } catch (Throwable t) {
            bundle = 0;
            singleErr = t;
        }
        if (!ok || bundle == 0) {
            Dx12Native.dx12AsyncBundleEnd(pool, 0);
            if (Dx12Native.PROF) Dx12RenderPassBackend.gProfFallbacks++;
            if (singleErr != null && !gLoggedSingleBundleError) {
                gLoggedSingleBundleError = true;
                LOGGER.warn("drawMultipleIndexed: single-bundle recording threw; escalating to parallel (draws={}, bindings={}, frameSlot={})",
                    n, bc, frameSlot, singleErr);
            } else if (Dx12Native.LOG_VERBOSE) {
                LOGGER.warn("drawMultipleIndexed: single-bundle alloc failed, escalating to parallel (draws={}, bindings={}, frameSlot={})",
                    n, bc, frameSlot);
            }
            return false;
        }
        final long profRec = Dx12Native.PROF ? System.nanoTime() : 0L;
        if (profRec != 0L) Dx12RenderPassBackend.gProfWorkersNs += profRec - profP2;
        if (!Dx12Native.dx12ExecuteBundle(ctx, bundle)) {
            throw new IllegalStateException("dx12ExecuteBundle failed (single bundle)");
        }
        if (profRec != 0L) Dx12RenderPassBackend.gProfExecuteNs += System.nanoTime() - profRec;
        pass.invalidateCachedState();
        return true;
    }

    private boolean executeParallel(Dx12RenderPassBackend pass, long ctx, Dx12AsyncContext async,
        long pool, long alloc, int frameSlot, long frameValue, long pipelineHandle,
        boolean useDepth, boolean sharedDesc, int bc, int n, int slotsNeeded,
        int workerCount, int[] bType, RenderPassBatchScratch s, long profP2) {
        final int perWorker = (n + workerCount - 1) / workerCount;
        if (this.batchBundles.length < workerCount) {
            this.batchBundles = new long[workerCount];
        } else {
            java.util.Arrays.fill(this.batchBundles, 0, workerCount, 0L);
        }
        final long[] bundles = this.batchBundles;
        this.batchFailed.set(false);
        this.batchRemaining.set(workerCount - 1);
        ExecutorService poolExec = async.workers();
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
        this.pbAlloc = alloc; this.pbPool = pool;
        this.pbFrameSlot = frameSlot; this.pbFrameValue = frameValue;
        this.pbPipelineHandle = pipelineHandle; this.pbUseDepth = useDepth;
        this.pbSharedDesc = sharedDesc; this.pbBc = bc; this.pbSlotsNeeded = slotsNeeded;
        this.pbBType = bType; this.pbBBuf = s.batchBBuf; this.pbBOff = s.batchBOff;
        this.pbBLen = s.batchBLen; this.pbBView = s.batchBView;
        this.pbIdxBuf = s.batchIdxBuf; this.pbIdxType = s.batchIdxType;
        this.pbIdxCount = s.batchIdxCount; this.pbFirstIdx = s.batchFirstIdx;
        this.pbBaseVert = s.batchBaseVert; this.pbVbSlot = s.batchVbSlot;
        this.pbVbBuf = s.batchVbBuf; this.pbVbOff = s.batchVbOff; this.pbVbStride = s.batchVbStride;
        for (int w = 1; w < workerCount; w++) {
            ParallelBundleTask task = this.batchTasks[w];
            task.start = w * perWorker;
            task.end = Math.min(n, task.start + perWorker);
            poolExec.execute(task);
        }
        this.runParallelBundlePartition(0, 0, Math.min(n, perWorker));
        awaitWorkers();
        final long profP3 = Dx12Native.PROF ? System.nanoTime() : 0L;
        if (profP3 != 0L) Dx12RenderPassBackend.gProfWorkersNs += profP3 - profP2;
        if (this.batchFailed.get()) {
            for (int w = 0; w < workerCount; w++) {
                if (bundles[w] == 0) Dx12Native.dx12AsyncBundleEnd(pool, w);
            }
            Dx12AsyncContext.countFallback();
            if (Dx12Native.PROF) Dx12RenderPassBackend.gProfFallbacks++;
            if (Dx12Native.LOG_VERBOSE) {
                LOGGER.warn("drawMultipleIndexed: parallel recording failed, falling back to serial (draws={}, bindings={}, worker={}/{})",
                    n, bc, frameSlot, workerCount);
            }
            return false;
        }
        for (int w = 0; w < workerCount; w++) {
            if (bundles[w] != 0 && !Dx12Native.dx12ExecuteBundle(ctx, bundles[w])) {
                throw new IllegalStateException("dx12ExecuteBundle failed for worker " + w);
            }
        }
        if (Dx12Native.PROF) Dx12RenderPassBackend.gProfExecuteNs += System.nanoTime() - profP3;
        pass.invalidateCachedState();
        return true;
    }

    private void awaitWorkers() {
        boolean interrupted = false;
        if (this.batchRemaining.get() > 0) {
            final boolean profJoin = Dx12RenderProf.ENABLED || Dx12RenderProf.SPIKE_TRACE;
            final long spinStartNs = System.nanoTime();
            int spin = 0;
            while (this.batchRemaining.get() > 0) {
                Thread.onSpinWait();
                if ((++spin & 0x3F) == 0 && System.nanoTime() - spinStartNs >= ASYNC_SPIN_NS) {
                    break;
                }
            }
            if (this.batchRemaining.get() > 0) {
                synchronized (this.batchWaitLock) {
                    while (this.batchRemaining.get() > 0) {
                        try {
                            this.batchWaitLock.wait();
                        } catch (InterruptedException e) {
                            interrupted = true;
                            this.batchFailed.set(true);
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
    }
}
