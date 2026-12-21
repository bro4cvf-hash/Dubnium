package com.xgdt.dx12.mixin;

import com.xgdt.dx12.particle.ParticleTickSlicer;
import java.util.Queue;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleGroup;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Adds countdown/remaining-count intra-tick slicing to {@link ParticleGroup}.
 *
 * <p>Uses {@code @Invoker("tickParticle")} so {@code CrashReport} generation matches vanilla.
 * Falls back to full synchronous {@link #tickParticles()} for non-{@code ArrayDeque} /
 * non-{@code EvictingQueue} containers.
 */
@Mixin(ParticleGroup.class)
public abstract class ParticleGroupTickSlicerMixin implements ParticleTickSlicer.SlicedGroup {

    @Shadow
    @Final
    protected ParticleEngine engine;

    @Shadow
    @Final
    protected Queue<Particle> particles;

    @Shadow
    public abstract void tickParticles();

    @Invoker("tickParticle")
    abstract void dx12_invokeTickParticle(Particle particle);

    @Unique
    private final ParticleTickSlicer.SliceState dx12_sliceState = new ParticleTickSlicer.SliceState();

    @Unique
    private final Consumer<Particle> dx12_tickConsumer = this::dx12_invokeTickParticle;

    @Unique
    private final Predicate<Particle> dx12_alivePredicate = Particle::isAlive;

    @Unique
    private final Consumer<Particle> dx12_removeConsumer =
        p -> ((ParticleTickSlicer.SlicedEngine) this.engine).dx12_decrementLimit(p);

    @Override
    @Unique
    public void dx12_beginSlicedTick() {
        if (!ParticleTickSlicer.supportsCycling(this.particles)) {
            this.dx12_sliceState.clear();
            this.tickParticles();
            return;
        }
        if (this.dx12_sliceState.hasRemaining()) {
            ParticleTickSlicer.flushRemaining(
                this.particles,
                this.dx12_sliceState,
                this.dx12_tickConsumer,
                this.dx12_alivePredicate,
                this.dx12_removeConsumer);
        }
        this.dx12_sliceState.beginTick(this.particles.size(), ParticleTickSlicer.DEFAULT_SLICES);
    }

    @Override
    @Unique
    public int dx12_drainSlicedTick() {
        return dx12_drainSlicedTick(0L);
    }

    @Override
    @Unique
    public int dx12_drainSlicedTick(long deadlineNs) {
        if (!this.dx12_sliceState.hasRemaining()) {
            return 0;
        }
        if (!ParticleTickSlicer.supportsCycling(this.particles)) {
            this.dx12_sliceState.clear();
            return 0;
        }
        return ParticleTickSlicer.drainSlice(
            this.particles,
            this.dx12_sliceState,
            this.dx12_tickConsumer,
            this.dx12_alivePredicate,
            this.dx12_removeConsumer,
            deadlineNs);
    }

    @Override
    @Unique
    public void dx12_clearSlice() {
        this.dx12_sliceState.clear();
    }
}
