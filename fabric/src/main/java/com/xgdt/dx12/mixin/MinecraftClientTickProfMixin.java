package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.dx12.PerfClock;
import com.xgdt.dx12.entity.ClientTickSlicer;
import com.xgdt.dx12.particle.ParticleTickSlicer;
import com.xgdt.dx12.world.AnimateTickSlicer;
import com.xgdt.dx12.world.BlockEntityTickSlicer;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.PacketProcessor;
import org.spongepowered.asm.mixin.Final;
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
    @Final
    public ParticleEngine particleEngine;

    @Shadow
    private volatile boolean pause;

    @Shadow
    private boolean isLevelRunningNormally() {
        throw new AssertionError();
    }

    @Shadow
    private void pick(float partialTicks) {
        throw new AssertionError();
    }

    @Inject(method = "renderFrame", at = @At("HEAD"), remap = false)
    private void dx12_drainTickEntitySlice(boolean advanceGameTime, CallbackInfo ci) {
        if (this.level == null) {
            ClientTickSlicer.clearShared();
            BlockEntityTickSlicer.clearShared();
            AnimateTickSlicer.clearShared();
            if (this.particleEngine != null) {
                ((ParticleTickSlicer.SlicedEngine) this.particleEngine).dx12_clearParticleSlices();
            }
            return;
        }
        if (this.pause) {
            return;
        }
        if (ClientTickSlicer.ENABLED && ClientTickSlicer.DEFAULT_SLICES > 1) {
            Dx12RenderProf.begin(Dx12RenderProf.SLICER_DRAIN);
            try {
                ClientTickSlicer.drainSharedSlice(this.level);
            } finally {
                Dx12RenderProf.end(Dx12RenderProf.SLICER_DRAIN);
            }
        }
        if (BlockEntityTickSlicer.ENABLED && BlockEntityTickSlicer.DEFAULT_SLICES > 1) {
            Dx12RenderProf.begin(Dx12RenderProf.SLICER_DRAIN);
            try {
                ((BlockEntityTickSlicer.SlicedLevel) this.level).dx12_drainBlockEntitySlice();
            } finally {
                Dx12RenderProf.end(Dx12RenderProf.SLICER_DRAIN);
            }
        }
        if (this.isLevelRunningNormally()) {
            if (AnimateTickSlicer.ENABLED && AnimateTickSlicer.DEFAULT_SLICES > 1) {
                Dx12RenderProf.begin(Dx12RenderProf.SLICER_DRAIN);
                try {
                    ((AnimateTickSlicer.SlicedLevel) this.level).dx12_drainAnimateTickSlice();
                } finally {
                    Dx12RenderProf.end(Dx12RenderProf.SLICER_DRAIN);
                }
            }
            if (ParticleTickSlicer.ENABLED && ParticleTickSlicer.DEFAULT_SLICES > 1
                    && this.particleEngine != null) {
                Dx12RenderProf.begin(Dx12RenderProf.SLICER_DRAIN);
                try {
                    ((ParticleTickSlicer.SlicedEngine) this.particleEngine).dx12_drainParticleSlice();
                } finally {
                    Dx12RenderProf.end(Dx12RenderProf.SLICER_DRAIN);
                }
            }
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
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;tickBlockEntities()V"),
        remap = false)
    private void dx12_profTickBlockEntities(ClientLevel level) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_BLOCK_ENTITIES);
        try {
            level.tickBlockEntities();
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_BLOCK_ENTITIES);
        }
    }

    @Redirect(
        method = "tick()V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientLevel;animateTick(III)V"),
        remap = false)
    private void dx12_profAnimateTick(ClientLevel level, int x, int y, int z) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_ANIMATE);
        try {
            level.animateTick(x, y, z);
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_ANIMATE);
        }
    }

    @Redirect(
        method = "runTick(Z)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"),
        remap = false)
    private void dx12_profProcessQueuedPackets(PacketProcessor processor) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_PACKETS);
        try {
            processor.processQueuedPackets();
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_PACKETS);
        }
    }

    @Inject(
        method = "runTick(Z)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/Minecraft;runAllTasks()V"),
        remap = false)
    private void dx12_profRunAllTasksHead(boolean advanceGameTime, CallbackInfo ci) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_TASKS);
    }

    @Inject(
        method = "runTick(Z)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/Minecraft;runAllTasks()V",
            shift = At.Shift.AFTER),
        remap = false)
    private void dx12_profRunAllTasksReturn(boolean advanceGameTime, CallbackInfo ci) {
        Dx12RenderProf.end(Dx12RenderProf.TICK_TASKS);
    }

    @Redirect(
        method = "runTick(Z)V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/texture/TextureManager;tick()V"),
        remap = false)
    private void dx12_profTextureManagerTick(TextureManager textureManager) {
        Dx12RenderProf.begin(Dx12RenderProf.ANIM_TEXTURES);
        try {
            textureManager.tick();
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.ANIM_TEXTURES);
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

    @Redirect(
        method = "tick()V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/Minecraft;pick(F)V"),
        remap = false)
    private void dx12_profTickPick(Minecraft instance, float partialTicks) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_PICK);
        try {
            this.pick(partialTicks);
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_PICK);
        }
    }

    @Redirect(
        method = "tick()V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/sounds/SoundManager;tick(Z)V"),
        remap = false)
    private void dx12_profTickSound(SoundManager soundManager, boolean isPaused) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_SOUND);
        try {
            soundManager.tick(isPaused);
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_SOUND);
        }
    }

    @Redirect(
        method = "tick()V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;tick()V"),
        remap = false)
    private void dx12_profTickGameRenderer(GameRenderer gameRenderer) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_GAME_RENDERER);
        try {
            gameRenderer.tick();
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_GAME_RENDERER);
        }
    }

    @Redirect(
        method = "tick()V",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/Gui;tick()V"),
        remap = false)
    private void dx12_profTickGui(Gui gui) {
        Dx12RenderProf.begin(Dx12RenderProf.TICK_GUI);
        try {
            gui.tick();
        } finally {
            Dx12RenderProf.end(Dx12RenderProf.TICK_GUI);
        }
    }
}
