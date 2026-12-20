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
 * Wave 6A: Optional compatibility hook for Particle Core ({@code particle_core}).
 *
 * <p>Uses {@link Pseudo} and {@code require = 0} so there is zero runtime cost or failure
 * when Particle Core is absent or uses a different versioned signature.
 */
@Pseudo
@Mixin(targets = "me.fzzyhmstrs.particle_core.PcClient", remap = false)
public abstract class ParticleCoreCompatMixin {

    @Unique
    private static boolean dx12$compatInitialized;

    @Inject(method = "onInitializeClient", at = @At("TAIL"), require = 0, remap = false)
    private void dx12$onParticleCoreInit(CallbackInfo ci) {
        if (!ModCompatFlags.isParticleCoreLoaded()) {
            return;
        }
        if (!Dx12Config.getInstance().isModCompatParticleCore()) {
            return;
        }
        dx12$compatInitialized = true;
    }
}
