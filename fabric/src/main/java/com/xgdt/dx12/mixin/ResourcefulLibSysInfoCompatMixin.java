package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Native sysinfo compatibility for ResourcefulLib on DirectXmod.
 *
 * <p>ResourcefulLib's {@code OperatingSystem.accept(SystemInfoBuilder)} calls
 * {@code GL11.glGetString(GL_VENDOR)} unconditionally without checking the active RenderPearl
 * backend. On D3D12 there is no OpenGL context, so return the real DX12 adapter/vendor string
 * from {@link DeviceInfo} instead.
 */
@Pseudo
@Mixin(targets = "com.teamresourceful.resourcefullib.client.sysinfo.defaults.OperatingSystem", remap = false)
public abstract class ResourcefulLibSysInfoCompatMixin {

    @Redirect(
        method = "accept",
        at = @At(
            value = "INVOKE",
            target = "Lorg/lwjgl/opengl/GL11;glGetString(I)Ljava/lang/String;"
        ),
        require = 0,
        remap = false
    )
    private static String dx12$getGpuVendorString(int name) {
        GpuDevice device = RenderSystem.tryGetDevice();
        if (device != null) {
            DeviceInfo info = device.getDeviceInfo();
            if (info != null && "DX12".equals(info.backendName())) {
                if (name == GL11.GL_RENDERER) {
                    return info.name();
                }
                if (name == GL11.GL_VENDOR) {
                    return info.vendorName() + " (" + info.name() + ")";
                }
                if (name == GL11.GL_VERSION) {
                    return info.driverInfo();
                }
                return info.name();
            }
        }
        return GL11.glGetString(name);
    }
}
