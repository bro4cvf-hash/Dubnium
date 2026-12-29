package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12RenderProf;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.ParticleEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Profiles {@link ParticleEngine#tick()} inside {@link Minecraft#tick()}.
 *
 * <p>Split from {@link MinecraftClientTickProfMixin} so {@link Dx12MixinPlugin} can skip it
 * cleanly when {@code asyncparticles} is installed (AsyncParticles redirects the same invoke).
 */
@Mixin(Minecraft.class)
public class MinecraftParticleTickProfMixin {

    @Redirect(
        method = "tick()V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/particle/ParticleEngine;tick()V"),
        remap = false)
    private void dx12_profTickParticles(ParticleEngine engine) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_PARTICLES);
        try {
            engine.tick();
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_PARTICLES);
        }
    }
}
