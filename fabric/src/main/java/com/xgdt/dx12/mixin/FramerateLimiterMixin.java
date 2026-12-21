package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.PreciseFramePacer;
import net.minecraft.client.FramerateLimiter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Delegates {@link FramerateLimiter#limitDisplayFPS(int)} to {@link PreciseFramePacer}.
 * When {@code MinecraftRunTickDebugMixin} has already paced the frame post-{@code tick()},
 * this cancels vanilla's end-of-frame sleep with zero double-pacing.
 */
@Mixin(FramerateLimiter.class)
public abstract class FramerateLimiterMixin {
    @Inject(method = "limitDisplayFPS", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dx12$preciseLimit(int framerateLimit, CallbackInfo ci) {
        if (PreciseFramePacer.onLimitDisplayFPS(framerateLimit)) {
            ci.cancel();
        }
    }
}
