package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12RenderProf;
import com.xgdt.dx12.dx12.PerfClock;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tracks Minecraft.tick() (20 Hz client tick) cost inside Dx12RenderProf so
 * tail spikes aligned with client ticks are attributed instead of falling into
 * unattributed frame residual.
 */
@Mixin(Minecraft.class)
public class MinecraftClientTickProfMixin {

    @Inject(method = "tick", at = @At("HEAD"), remap = false)
    private void dx12_profTickHead(CallbackInfo ci) {
        PerfClock.advanceTick();
        Dx12RenderProf.begin(Dx12RenderProf.CLIENT_TICK);
    }

    @Inject(method = "tick", at = @At("RETURN"), remap = false)
    private void dx12_profTickReturn(CallbackInfo ci) {
        Dx12RenderProf.end(Dx12RenderProf.CLIENT_TICK);
    }
}
