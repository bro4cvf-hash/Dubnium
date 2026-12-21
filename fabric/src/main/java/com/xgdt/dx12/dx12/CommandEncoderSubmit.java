package com.xgdt.dx12.dx12;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.jspecify.annotations.Nullable;

/**
 * Async/sync submit and teardown orchestration helpers extracted from
 * {@link Dx12CommandEncoderBackend}.
 */
@Environment(EnvType.CLIENT)
final class CommandEncoderSubmit {
    private CommandEncoderSubmit() {}

    static void submitUploadSync(Dx12CommandEncoderBackend enc,
        CommandEncoderStateCache stateCache, CommandEncoderCallbacks callbacks,
        Dx12TransientMemory transientMemory) {
        Dx12StickyPass.flushIfOpen(enc);
        stateCache.flushPendingClears();
        submitSyncFallback(enc, callbacks, transientMemory);
    }

    static void submit(Dx12CommandEncoderBackend enc, @Nullable Dx12Device device,
        CommandEncoderStateCache stateCache, CommandEncoderCallbacks callbacks,
        Dx12TransientMemory transientMemory) {
        enc.settlePendingSubmit();
        Dx12StickyPass.flushIfOpen(enc);
        stateCache.flushPendingClears();
        long fenceBefore = Dx12Native.LOG_VERBOSE ? Dx12Native.dx12GetFenceValue(enc.ctx) : 0L;
        if (!Dx12Native.dx12AsyncRenderBeginFrame(enc.ctx)) {
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] submit: SYNC fallback (no active surface or previous frame pending) fence=" + fenceBefore);
                System.err.flush();
            }
            submitSyncFallback(enc, callbacks, transientMemory);
            return;
        }
        enc.inAsyncSubmit = true;
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] submit: ASYNC path fence=" + fenceBefore);
            System.err.flush();
        }
        final boolean prof = Dx12Native.PROF;
        final long profStart = prof ? System.nanoTime() : 0L;
        if (prof) CommandEncoderDiagnostics.recordSubmitStart(profStart);
        final boolean trace = prof || Dx12RenderProf.SPIKE_TRACE;
        long profT0 = trace ? System.nanoTime() : 0L;
        boolean recordingReady = Dx12Native.dx12AsyncRenderWaitRecordingReady(enc.ctx, 5_000L);
        if (trace) {
            long dt = System.nanoTime() - profT0;
            if (prof) CommandEncoderDiagnostics.recordRecordingReadyNs(dt);
            if (Dx12RenderProf.SPIKE_TRACE) Dx12RenderProf.lastRecordingReadyNs += dt;
        }
        if (!recordingReady) {
            System.err.println("[dx12] [P41] asyncRenderWaitRecordingReady timeout after 5000ms — falling back to SYNC, ctx=0x"
                + Long.toHexString(enc.ctx));
            System.err.flush();
            Dx12Native.dx12ClearAsyncRenderCtx();
            enc.needsNativeListCheck = true;
            submitSyncFallback(enc, callbacks, transientMemory);
            enc.needsNativeListCheck = true;
            return;
        }
        enc.preSubmitQueueFence = Dx12Native.dx12GetFenceValue(enc.ctx);
        Dx12Native.dx12AsyncSendCommandsReady(enc.ctx);
        callbacks.markSubmitted(0L);
        enc.invalidatePipelineCache();
        enc.listOpen = false;
        enc.pendingSubmit = true;
        transientMemory.rotate();
        CommandEncoderDiagnostics.dumpAfterSubmit(enc.ctx, device);
        if (Dx12Native.LOG_VERBOSE && (fenceBefore % 30L) == 0) {
            System.err.println("[dx12-java] submit(async): frame=" + fenceBefore
                + " ctx=" + Long.toHexString(enc.ctx));
            System.err.flush();
        }
        if (prof) CommandEncoderDiagnostics.recordSubmitEndAndMaybeReport(profStart);
        enc.inAsyncSubmit = false;
    }

    static void submitSyncFallback(Dx12CommandEncoderBackend enc,
        CommandEncoderCallbacks callbacks, Dx12TransientMemory transientMemory) {
        Dx12Native.dx12BeginCommandList(enc.ctx);
        enc.invalidatePipelineCache();
        long submittedFence = Dx12Native.dx12Submit(enc.ctx);
        callbacks.markSubmitted(submittedFence);
        enc.invalidatePipelineCache();
        enc.listOpen = false;
        transientMemory.rotate();
    }

    static void settlePendingSubmit(Dx12CommandEncoderBackend enc,
        CommandEncoderCallbacks callbacks) {
        if (!enc.pendingSubmit) {
            return;
        }
        enc.pendingSubmit = false;
        final boolean prof = Dx12Native.PROF;
        final boolean trace = prof || Dx12RenderProf.SPIKE_TRACE;
        long t0 = trace ? System.nanoTime() : 0L;
        boolean completed = Dx12Native.dx12AsyncRenderWaitComplete(enc.ctx, 10_000L);
        if (trace) {
            long dt = System.nanoTime() - t0;
            if (prof) CommandEncoderDiagnostics.recordWaitSubmitNs(dt);
            if (Dx12RenderProf.SPIKE_TRACE) Dx12RenderProf.lastWaitSubmitNs += dt;
        }
        if (!completed) {
            enc.needsNativeListCheck = true;
            enc.invalidatePipelineCache();
            System.err.println("[dx12] [P33] asyncRenderWaitComplete timeout! ctx=0x"
                + Long.toHexString(enc.ctx));
            System.err.flush();
            return;
        }
        if (!callbacks.isEmpty()) {
            callbacks.assignSubmittedFences(Dx12Native.dx12GetFenceValue(enc.ctx));
        }
    }

    static void close(Dx12CommandEncoderBackend enc, @Nullable Dx12Device device,
        CommandEncoderStateCache stateCache, CommandEncoderCallbacks callbacks,
        Dx12TransientMemory transientMemory) {
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] close: begin");
            System.err.flush();
        }
        enc.settlePendingSubmit();
        callbacks.drainOnClose();
        Dx12StickyPass.flushIfOpen(enc);
        stateCache.flushPendingClears();
        enc.closeActiveRenderPass();
        Dx12Native.dx12EndCommandList(enc.ctx);
        enc.invalidatePipelineCache();
        enc.listOpen = false;
        if (device == null) {
            Dx12Native.dx12DestroyCommandEncoder(enc.ctx);
            if (Dx12Native.LOG_VERBOSE) {
                System.err.println("[dx12-java] close: after destroyCommandEncoder");
                System.err.flush();
            }
        }
        transientMemory.close();
        if (Dx12Native.LOG_VERBOSE) {
            System.err.println("[dx12-java] close: after transientMemory.close");
            System.err.flush();
        }
    }
}
