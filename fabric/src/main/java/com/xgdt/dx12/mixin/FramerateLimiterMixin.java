package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12Backend;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.client.FramerateLimiter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces vanilla MC 26.2's {@link FramerateLimiter#limitDisplayFPS(int)} with a
 * low-jitter hybrid phase-locked pacer.
 *
 * <p>Vanilla parks via {@code LockSupport.parkNanos} with only a 0.5 ms spin cushion
 * and caps {@code averageOvershootNs} at 2.0 ms; on Windows this routinely oversleeps
 * 1.5–4.0 ms at 240 FPS (4.17 ms budget), tanking 1% / 0.1% lows and drifting the
 * average to 239 FPS. This limiter parks only when more than 3.2 ms remain (leaving
 * a 2.5 ms spin cushion) and spins with {@link Thread#onSpinWait()} to the exact
 * nanosecond target. Disable with {@code -Ddx12.preciseLimiter=0}.
 */
@Mixin(FramerateLimiter.class)
public abstract class FramerateLimiterMixin {
    private static final boolean ENABLED = !"0".equals(
        System.getProperty("dx12.preciseLimiter", System.getenv("DX12_PRECISE_LIMITER")));
    private static final long ONE_SECOND_NS = 1_000_000_000L;
    private static final long PARK_THRESHOLD_NS = 3_200_000L;
    private static final long SPIN_CUSHION_NS = 2_500_000L;

    private static long dx12$lastTargetNs;
    private static int dx12$lastLimit;

    @Inject(method = "limitDisplayFPS", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dx12$preciseLimit(int framerateLimit, CallbackInfo ci) {
        if (Dx12Backend.isReflexActive()) {
            // Reflex owns frame-start FPS pacing; cancel end-of-frame sleep to avoid double-pacing.
            dx12$lastTargetNs = 0L;
            dx12$lastLimit = framerateLimit;
            ci.cancel();
            return;
        }
        if (!ENABLED) {
            return;
        }
        ci.cancel();
        if (framerateLimit <= 0 || framerateLimit >= 260) {
            dx12$lastTargetNs = System.nanoTime();
            dx12$lastLimit = framerateLimit;
            return;
        }

        final long frameNs = ONE_SECOND_NS / framerateLimit;
        long now = System.nanoTime();
        if (dx12$lastLimit != framerateLimit || dx12$lastTargetNs == 0L) {
            dx12$lastLimit = framerateLimit;
            dx12$lastTargetNs = now;
            return;
        }

        final long targetNs = dx12$lastTargetNs + frameNs;
        long remaining = targetNs - now;
        while (remaining > 0L) {
            if (remaining > PARK_THRESHOLD_NS && !Thread.currentThread().isInterrupted()) {
                LockSupport.parkNanos(remaining - SPIN_CUSHION_NS);
            } else {
                Thread.onSpinWait();
            }
            now = System.nanoTime();
            remaining = targetNs - now;
        }

        // Phase-lock when on time; reset cleanly after real stalls (>1 extra frame) so we don't burst.
        dx12$lastTargetNs = (now - targetNs <= frameNs) ? targetNs : now;
    }
}
