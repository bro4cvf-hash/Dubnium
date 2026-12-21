package com.xgdt.dx12.dx12;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Lightweight single-thread sticky LOAD render pass coalescer for GPU-driven mixins.
 *
 * <p>Keeps {@code OMSetRenderTargets} open across consecutive GPU mixin draws targeting the same
 * {@code (cmdCtx, colorHandle, depthHandle, width, height)} to eliminate redundant native
 * {@code dx12BeginRenderPass}/{@code dx12EndRenderPass} pairs and pipeline cache invalidations.
 *
 * <p><strong>D3D12 invariant:</strong> Any operation that requires {@code COPY_DEST},
 * {@code COPY_SOURCE}, {@code UNORDERED_ACCESS}, non-graphics barriers, vanilla
 * {@code createRenderPass}, or command-list submit/close MUST call
 * {@link #flushIfOpen(Dx12CommandEncoderBackend)} first.
 */
@Environment(EnvType.CLIENT)
public final class Dx12StickyPass {
    private static boolean open;
    private static long cmdCtx;
    private static long colorHandle;
    private static long depthHandle;
    private static int width;
    private static int height;

    private static final long[] COLOR_TEX = new long[1];
    private static final int[] COLOR_MIPS = new int[1];
    private static final byte[] CLEAR_FLAGS = new byte[1];
    private static final float[] CLEAR_COLORS = new float[4];
    private static final byte[] DEPTH_CLEAR_FLAG = new byte[1];
    private static final double[] DEPTH_CLEAR_VAL = new double[1];

    private Dx12StickyPass() {
    }

    /**
     * Ensures a LOAD sticky render pass is open for the given encoder and render target.
     *
     * @return {@code true} if the target pass is open (either reused as a no-op or newly opened).
     */
    public static boolean ensure(
            Dx12CommandEncoderBackend encoder,
            long color,
            long depth,
            int w,
            int h) {
        if (encoder == null || encoder.dx12HasActiveRenderPass() || color == 0L || w <= 0 || h <= 0) {
            return false;
        }
        long ctx = encoder.dx12NativeHandle();
        if (ctx == 0L) {
            return false;
        }
        if (encoder.ensureListOpenReopened() && cmdCtx == ctx) {
            reset();
        }
        if (open
                && cmdCtx == ctx
                && colorHandle == color
                && depthHandle == depth
                && width == w
                && height == h
                && !encoder.hasAnyPendingClears()) {
            return true;
        }
        if (open) {
            long prevCtx = cmdCtx;
            flushIfOpen(prevCtx);
            if (prevCtx == ctx) {
                encoder.dx12InvalidatePipelineCache();
            }
        }
        COLOR_TEX[0] = color;
        COLOR_MIPS[0] = 0;
        encoder.consumePendingClearsForStickyPass(
                color,
                depth,
                CLEAR_FLAGS,
                CLEAR_COLORS,
                DEPTH_CLEAR_FLAG,
                DEPTH_CLEAR_VAL);
        Dx12Native.dx12BeginRenderPass(
                ctx,
                COLOR_TEX,
                COLOR_MIPS,
                CLEAR_FLAGS,
                CLEAR_COLORS,
                depth,
                0,
                DEPTH_CLEAR_FLAG[0],
                DEPTH_CLEAR_VAL[0],
                0,
                0,
                w,
                h);
        open = true;
        cmdCtx = ctx;
        colorHandle = color;
        depthHandle = depth;
        width = w;
        height = h;
        return true;
    }

    /**
     * Closes the sticky render pass if it is open on {@code encoder} and invalidates the
     * encoder's cross-pass pipeline/descriptor cache.
     */
    public static void flushIfOpen(Dx12CommandEncoderBackend encoder) {
        if (!open || encoder == null) {
            return;
        }
        long ctx = encoder.dx12NativeHandle();
        if (ctx == 0L || cmdCtx != ctx) {
            return;
        }
        long prevCtx = cmdCtx;
        reset();
        Dx12Native.dx12EndRenderPass(prevCtx);
        encoder.dx12InvalidatePipelineCache();
    }

    /**
     * Convenience overload that closes the sticky render pass if it is open on {@code ctx}.
     */
    public static void flushIfOpen(long ctx) {
        if (!open || ctx == 0L || cmdCtx != ctx) {
            return;
        }
        long prevCtx = cmdCtx;
        reset();
        Dx12Native.dx12EndRenderPass(prevCtx);
        Dx12CommandEncoderBackend shared = Dx12Device.sharedEncoder();
        if (shared != null && shared.dx12NativeHandle() == prevCtx) {
            shared.dx12InvalidatePipelineCache();
        }
    }

    /**
     * Clears tracked sticky pass state if it belongs to {@code ctx} without issuing a native call.
     */
    static void resetIfCtx(long ctx) {
        if (open && cmdCtx == ctx) {
            reset();
        }
    }

    /**
     * Clears tracked sticky pass state without issuing a native call. Only use when the command
     * list was already aborted or reset externally.
     */
    public static void reset() {
        open = false;
        cmdCtx = 0L;
        colorHandle = 0L;
        depthHandle = 0L;
        width = 0;
        height = 0;
    }
}
