package com.xgdt.dx12.mixin;

import com.xgdt.dx12.compat.PhysicsModCompatHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Honest D3D12 capability reporting for Physics Mod liquid compute shaders.
 *
 * <p>Avoids probing OpenGL {@code GL.getCapabilities()} when there is no OpenGL context on D3D12.
 */
@Pseudo
@Mixin(targets = "net.diebuddies.physics.liquid.compute.LiquidComputeSupport", remap = false)
public abstract class LiquidComputeSupportCompatMixin {

    @Inject(method = "availability", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private static void dx12$reportLiquidComputeAvailability(CallbackInfoReturnable<Object> cir) {
        if (!PhysicsModCompatHelper.isDx12Active()) {
            return;
        }
        Object unsupported = PhysicsModCompatHelper.createUnsupportedLiquidAvailability();
        if (unsupported != null) {
            cir.setReturnValue(unsupported);
        }
    }
}
