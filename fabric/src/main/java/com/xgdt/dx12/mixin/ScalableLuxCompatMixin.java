package com.xgdt.dx12.mixin;

import com.xgdt.dx12.compat.ClientLightBudget;
import com.xgdt.dx12.compat.ModCompatFlags;
import com.xgdt.dx12.config.Dx12Config;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 6A: Optional compatibility hook for ScalableLux ({@code scalablelux}).
 *
 * <p>Uses {@link Pseudo} and {@code require = 0} so there is zero runtime cost or failure
 * when ScalableLux is absent or uses a different versioned signature.
 */
@Pseudo
@Mixin(targets = "ca.spottedleaf.starlight.common.light.StarLightInterface", remap = false)
public abstract class ScalableLuxCompatMixin {

    @Inject(method = "propagateChanges", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void dx12$guardScalableLuxBudget(CallbackInfoReturnable<Integer> cir) {
        if (!ModCompatFlags.isScalableLuxLoaded()) {
            return;
        }
        Dx12Config cfg = Dx12Config.getInstance();
        if (!cfg.isModCompatScalableLux() || !cfg.isClientLightBudget()) {
            return;
        }
        if (!ClientLightBudget.shouldRunCurrentFrame()) {
            cir.setReturnValue(0);
        }
    }
}
