package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.audio.DeviceTracker;
import com.xgdt.dx12.config.SoundDeviceThrottleHelper;
import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Throttles OS audio device enumeration polling in {@link SoundEngine#shouldChangeDevice()}
 * from 20 Hz to 1 Hz (every 20 ticks). Tick 0 and post-reload ticks always poll immediately,
 * and disconnected devices still trigger {@link DeviceTracker#forceRefresh()} unthrottled.
 */
@Mixin(SoundEngine.class)
public abstract class SoundEngineDeviceThrottleMixin {

    @Unique
    private int dx12_devicePollTick;

    @Redirect(
        method = "shouldChangeDevice()Z",
        at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/audio/DeviceTracker;tick()V"),
        remap = false
    )
    private void dx12_throttleDeviceTrackerTick(DeviceTracker tracker) {
        if (!SoundDeviceThrottleHelper.ENABLED || SoundDeviceThrottleHelper.shouldPoll(this.dx12_devicePollTick)) {
            tracker.tick();
        }
        this.dx12_devicePollTick = SoundDeviceThrottleHelper.nextTick(this.dx12_devicePollTick);
    }

    @Inject(method = "reload()V", at = @At("HEAD"), remap = false)
    private void dx12_resetDevicePollOnReload(CallbackInfo ci) {
        this.dx12_devicePollTick = 0;
    }
}
