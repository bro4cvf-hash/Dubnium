package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.dx12.PerfClock;
import com.xgdt.dx12.entity.ClientTickSlicer;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.ParticleEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tracks Minecraft.tick() (20 Hz client tick) cost inside Dx12RenderProf so
 * tail spikes aligned with client ticks are attributed instead of falling into
 * unattributed frame residual.
 */
@Mixin(Minecraft.class)
public class MinecraftClientTickProfMixin {

    @Shadow
    public ClientLevel level;

    @Shadow
    private volatile boolean pause;

    @Inject(method = "renderFrame", at = @At("HEAD"), remap = false)
    private void dx12_drainTickEntitySlice(boolean advanceGameTime, CallbackInfo ci) {
        if (!ClientTickSlicer.ENABLED || ClientTickSlicer.DEFAULT_SLICES <= 1) {
            return;
        }
        if (this.level == null) {
            ClientTickSlicer.clearShared();
            return;
        }
        if (this.pause) {
            return;
        }
        Dx12RenderProf.begin(Dx12RenderProf.TICK_ENTITIES);
        try {
            ClientTickSlicer.drainSharedSlice(this.level);
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_ENTITIES);
        }
    }

    @Inject(method = "tick", at = @At("HEAD"), remap = false)
    private void dx12_profTickHead(CallbackInfo ci) {
        PerfClock.advanceTick();
        Dx12RenderProf.begin(Dx12RenderProf.CLIENT_TICK);
    }

    @Inject(method = "tick", at = @At("RETURN"), remap = false)
    private void dx12_profTickReturn(CallbackInfo ci) {
        Dx12RenderProf.end(Dx12RenderProf.CLIENT_TICK);
    }

    @Redirect(
        method = "tick()V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;tickEntities()V"),
        remap = false)
    private void dx12_profTickEntities(ClientLevel level) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_ENTITIES);
        try {
            level.tickEntities();
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_ENTITIES);
        }
    }

    @Redirect(
        method = "tick()V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;tick(Ljava/util/function/BooleanSupplier;)V"),
        remap = false)
    private void dx12_profTickChunks(ClientLevel level, BooleanSupplier haveTime) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_CHUNKS);
        try {
            level.tick(haveTime);
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_CHUNKS);
        }
    }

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
