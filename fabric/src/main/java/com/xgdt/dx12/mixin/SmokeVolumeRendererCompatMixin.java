package com.xgdt.dx12.mixin;

import com.xgdt.dx12.compat.PhysicsModCompatHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Honest D3D12 capability reporting for Physics Mod volumetric smoke compute shaders.
 *
 * <p>Prevents {@code SmokeVolumeRenderer.supportsVolumetricSmoke()} from probing
 * {@code GLCompat.features()} / {@code GL.getCapabilities()} when no OpenGL context exists.
 */
@Pseudo
@Mixin(targets = "net.diebuddies.render.SmokeVolumeRenderer", remap = false)
public abstract class SmokeVolumeRendererCompatMixin {

    @Inject(method = "supportsVolumetricSmoke", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private static void dx12$reportVolumetricSmokeSupport(CallbackInfoReturnable<Boolean> cir) {
        if (PhysicsModCompatHelper.isDx12Active()) {
            cir.setReturnValue(Boolean.FALSE);
        }
    }
}
