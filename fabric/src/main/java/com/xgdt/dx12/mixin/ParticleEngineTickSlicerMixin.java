package com.xgdt.dx12.mixin;

import com.xgdt.dx12.particle.ParticleTickSlicer;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.function.Function;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleGroup;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.TrackingEmitter;
import net.minecraft.core.particles.ParticleLimit;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Slices {@link ParticleEngine#tick()} across render frames using the countdown model on
 * each {@link ParticleGroup}. Replaces {@code Lists.newArrayList() + removeAll()} on
 * {@code trackingEmitters} with zero-alloc {@link Iterator#remove()}.
 */
@Mixin(ParticleEngine.class)
public abstract class ParticleEngineTickSlicerMixin implements ParticleTickSlicer.SlicedEngine {

    @Shadow
    @Final
    private Map<ParticleRenderType, ParticleGroup<?>> particles;

    @Shadow
    @Final
    private Queue<TrackingEmitter> trackingEmitters;

    @Shadow
    @Final
    private Queue<Particle> particlesToAdd;

    @Shadow
    protected abstract void updateCount(ParticleLimit limit, int delta);

    @Invoker("createParticleGroup")
    abstract ParticleGroup<?> dx12_invokeCreateParticleGroup(ParticleRenderType type);

    @Unique
    private final Function<ParticleRenderType, ParticleGroup<?>> dx12_groupFactory =
        this::dx12_invokeCreateParticleGroup;

    @Unique
    private int dx12_groupStart;

    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_sliceParticleTick(CallbackInfo ci) {
        if (!ParticleTickSlicer.ENABLED || ParticleTickSlicer.DEFAULT_SLICES <= 1) {
            return;
        }
        // 1. Flush leftover ticks and snapshot remaining/budget BEFORE draining particlesToAdd.
        for (ParticleGroup<?> group : this.particles.values()) {
            ((ParticleTickSlicer.SlicedGroup) group).dx12_beginSlicedTick();
        }
        // 2. Zero-alloc trackingEmitters iteration (avoids Lists.newArrayList + removeAll).
        if (!this.trackingEmitters.isEmpty()) {
            Iterator<TrackingEmitter> it = this.trackingEmitters.iterator();
            while (it.hasNext()) {
                TrackingEmitter emitter = it.next();
                emitter.tick();
                if (!emitter.isAlive()) {
                    it.remove();
                }
            }
        }
        // 3. Drain particlesToAdd to group tails after remaining is recorded (no early double-tick).
        if (!this.particlesToAdd.isEmpty()) {
            Particle p;
            while ((p = this.particlesToAdd.poll()) != null) {
                ParticleGroup<?> group = this.particles.computeIfAbsent(p.getGroup(), this.dx12_groupFactory);
                if (!group.add(p)) {
                    this.dx12_decrementLimit(p);
                }
            }
        }
        ci.cancel();
    }

    @Inject(method = "clearParticles()V", at = @At("HEAD"), remap = false)
    private void dx12_clearSlicesOnClear(CallbackInfo ci) {
        this.dx12_clearParticleSlices();
    }

    @Inject(
        method = "setLevel(Lnet/minecraft/client/multiplayer/ClientLevel;)V",
        at = @At("HEAD"),
        remap = false)
    private void dx12_clearSlicesOnSetLevel(ClientLevel level, CallbackInfo ci) {
        this.dx12_clearParticleSlices();
    }

    @Override
    @Unique
    public int dx12_drainParticleSlice() {
        return dx12_drainParticleSlice(0L);
    }

    @Override
    @Unique
    public int dx12_drainParticleSlice(long deadlineNs) {
        int size = this.particles.size();
        if (size == 0) {
            return 0;
        }
        int start = this.dx12_groupStart;
        if (start >= size) {
            start = 0;
        }
        int drained = 0;
        int idx = 0;
        for (ParticleGroup<?> group : this.particles.values()) {
            if (idx++ < start) {
                continue;
            }
            drained += ((ParticleTickSlicer.SlicedGroup) group).dx12_drainSlicedTick(deadlineNs);
            if (deadlineNs > 0L && drained > 0 && System.nanoTime() >= deadlineNs) {
                this.dx12_groupStart = idx >= size ? 0 : idx;
                return drained;
            }
        }
        idx = 0;
        for (ParticleGroup<?> group : this.particles.values()) {
            if (idx >= start) {
                break;
            }
            idx++;
            drained += ((ParticleTickSlicer.SlicedGroup) group).dx12_drainSlicedTick(deadlineNs);
            if (deadlineNs > 0L && drained > 0 && System.nanoTime() >= deadlineNs) {
                this.dx12_groupStart = idx >= size ? 0 : idx;
                return drained;
            }
        }
        this.dx12_groupStart = (start + 1) >= size ? 0 : (start + 1);
        return drained;
    }

    @Override
    @Unique
    public void dx12_clearParticleSlices() {
        for (ParticleGroup<?> group : this.particles.values()) {
            ((ParticleTickSlicer.SlicedGroup) group).dx12_clearSlice();
        }
    }

    @Override
    @Unique
    public void dx12_decrementLimit(Object particle) {
        Optional<ParticleLimit> limit = ((Particle) particle).getParticleLimit();
        if (limit.isPresent()) {
            this.updateCount(limit.get(), -1);
        }
    }
}
