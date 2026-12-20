package com.xgdt.dx12.mixin;

import com.xgdt.dx12.particle.ParticleToggleRegistry;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.core.particles.ParticleOptions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 7A: zero-allocation particle toggle filtering in {@link ParticleEngine#createParticle}
 * plus a null-safe guard in {@link ParticleEngine#add(Particle)} to prevent vanilla NPEs
 * when firework/sub-particle spawns return {@code null}.
 * <p>
 * Note: in MC 26.2, block-break / block-breaking particle spawning lives on
 * {@code ClientLevel#addDestroyBlockEffect} and {@code ClientLevel#addBreakingBlockEffect}
 * (not on {@code ParticleEngine}).
 */
@Mixin(ParticleEngine.class)
public abstract class ParticleToggleMixin {

    @Inject(method = "createParticle", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$filterCreateParticle(
        ParticleOptions options,
        double x,
        double y,
        double z,
        double xd,
        double yd,
        double zd,
        CallbackInfoReturnable<Particle> cir
    ) {
        if (options == null || !ParticleToggleRegistry.isParticleAllowed(options.getType())) {
            cir.setReturnValue(null);
        }
    }

    @Inject(method = "add", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$guardNullParticleAdd(Particle particle, CallbackInfo ci) {
        if (particle == null) {
            ci.cancel();
        }
    }
}
