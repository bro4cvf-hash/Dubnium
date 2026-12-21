package com.xgdt.dx12.mixin;

import com.xgdt.dx12.particle.CyclingParticleIterator;
import java.util.Iterator;
import java.util.Queue;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleGroup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Replaces {@link Queue#iterator()} inside {@link ParticleGroup#tickParticles()} with
 * {@link CyclingParticleIterator} so dead-particle removal is O(1) instead of O(n)
 * {@code ArrayDeque.delete()} shifts during explosion/burst expirations.
 *
 * <p>Bytecode-verified against MC 26.2 {@code ParticleGroup.tickParticles()V}: exactly one
 * {@code Queue.iterator()Ljava/util/Iterator;} invoke exists.
 */
@Mixin(ParticleGroup.class)
public abstract class ParticleGroupTickIteratorMixin {

    @Redirect(
        method = "tickParticles()V",
        at = @At(
            value = "INVOKE",
            target = "Ljava/util/Queue;iterator()Ljava/util/Iterator;"
        ),
        remap = false
    )
    private Iterator<Particle> dx12$useCyclingIterator(Queue<Particle> queue) {
        return CyclingParticleIterator.ofOrFallback(queue);
    }
}
