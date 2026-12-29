package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import com.xgdt.dx12.dx12.Dx12Device;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Unlocks native D3D12 3D/volume textures ({@code USAGE_VOLUME = 64}) through RenderPearl's
 * {@link FrontendGpuDevice#createTexture} validation gate.
 *
 * <p>DirectXmod's native backend already implements {@code D3D12_RESOURCE_DIMENSION_TEXTURE3D}
 * textures, SRVs, and slice uploads when {@code (usage & 64) != 0}.
 */
@Mixin(FrontendGpuDevice.class)
public abstract class FrontendGpuDeviceVolumeMixin {

    private static final int DX12_USAGE_VOLUME = 64;

    @Shadow
    @Final
    private GpuDeviceBackend backend;

    @Inject(method = "verifyTextureCreationArgs", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$allowNativeVolumeTextures(
        int usage, int width, int height, int depthOrLayers, int mipLevels, CallbackInfo ci
    ) {
        if (!(this.backend instanceof Dx12Device)) {
            return;
        }
        if ((usage & DX12_USAGE_VOLUME) == 0 || depthOrLayers <= 1) {
            return;
        }
        if (width >= 1 && height >= 1 && depthOrLayers >= 1 && mipLevels >= 1) {
            ci.cancel();
        }
    }
}
