package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Native RenderPearl multi-draw backend routing for Sodium 0.9.2+ on DirectXmod.
 *
 * <p>Sodium's {@code DrawBackend.chooseBackend()} checks {@code instanceof VulkanDevice} before
 * honoring {@link DeviceFeatures#multiDrawDirectInterleaved()}. Neither {@code VKMultiDrawContext}
 * nor {@code VKMultiDrawBatch} invokes Vulkan directly — both operate purely through RenderPearl's
 * {@code RenderPass.multiDrawIndexed(IntBuffer, int, int, int)}, which D3D12 implements natively
 * via {@code dx12DrawIndexedIndirectBatch}.
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend", remap = false)
public abstract class SodiumDrawBackendCompatMixin {

    @Inject(method = "chooseBackend", at = @At("HEAD"), cancellable = true, remap = false)
    private static <E extends Enum<E>> void dx12$selectNativeMultiDrawBackend(CallbackInfoReturnable<E> cir) {
        GpuDevice device = RenderSystem.tryGetDevice();
        if (device == null) {
            return;
        }
        DeviceInfo info = device.getDeviceInfo();
        if (info == null || !"DX12".equals(info.backendName())) {
            return;
        }
        DeviceFeatures features = info.features();
        String targetEnum = features.multiDrawDirectInterleaved()
            ? "VK_MULTIDRAW"
            : (features.multiDrawIndirect() ? "VK_INDIRECT" : null);
        if (targetEnum == null) {
            return;
        }
        try {
            @SuppressWarnings("unchecked")
            Class<E> enumClass = (Class<E>) Class.forName(
                "net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend");
            cir.setReturnValue(Enum.valueOf(enumClass, targetEnum));
        } catch (Throwable ignored) {
            // Fall through to Sodium's default selection (which still works via multiDrawDirectSeparate).
        }
    }
}
