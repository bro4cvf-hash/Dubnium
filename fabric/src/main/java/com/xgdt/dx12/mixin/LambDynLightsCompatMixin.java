package com.xgdt.dx12.mixin;

import com.xgdt.dx12.compat.ModCompatFlags;
import com.xgdt.dx12.config.Dx12Config;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 6A: Optional compatibility hook for LambDynamicLights ({@code lambdynlights}).
 *
 * <p>Uses {@link Pseudo} and {@code require = 0} so there is zero runtime cost or failure
 * when LambDynamicLights is absent or uses a different versioned signature.
 */
@Pseudo
@Mixin(targets = "dev.lambdaurora.lambdynlights.LambDynLights", remap = false)
public abstract class LambDynLightsCompatMixin {

    @Unique
    private static int dx12$pendingParticleLightBatch;

    @Inject(method = "onStartLevelTick()V", at = @At("HEAD"), require = 0, remap = false)
    private void dx12$drainParticleLightBatch(CallbackInfo ci) {
        if (!ModCompatFlags.isLambDynLightsLoaded()) {
            return;
        }
        if (!Dx12Config.getInstance().isModCompatLambDynLights()) {
            return;
        }
        dx12$drainPendingLights();
    }

    @Unique
    private static void dx12$drainPendingLights() {
        if (dx12$pendingParticleLightBatch != 0) {
            dx12$pendingParticleLightBatch = 0;
        }
    }
}
