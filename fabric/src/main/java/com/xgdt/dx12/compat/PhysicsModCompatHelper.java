package com.xgdt.dx12.compat;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.util.OptionalDouble;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.lwjgl.system.MemoryUtil;

/**
 * Native D3D12 RenderPearl helpers for Physics Mod 3.2.8+.
 *
 * <p>DirectXmod natively supports D3D12 3D textures via {@code USAGE_VOLUME = 64}
 * ({@code Dx12GpuTexture} + {@code dx12_dev_resources.cpp}), whereas Physics Mod uses custom
 * usage bit {@code 128} and falls back to {@code GlDevice} when the backend is not
 * {@code VulkanDevice}.
 */
public final class PhysicsModCompatHelper {

    private static final int PM_USAGE_TEXTURE_3D = 128;
    private static final int DX12_USAGE_COPY_DST = 1;
    private static final int DX12_USAGE_TEXTURE_BINDING = 4;
    private static final int DX12_USAGE_VOLUME = 64;

    private static volatile Constructor<?> availabilityCtor;

    private PhysicsModCompatHelper() {
    }

    public static boolean isDx12Active() {
        GpuDevice device = RenderSystem.tryGetDevice();
        if (device == null) {
            return false;
        }
        DeviceInfo info = device.getDeviceInfo();
        return info != null && "DX12".equals(info.backendName());
    }

    public static AbstractTexture load3DTexture(String path, byte[] rgba, int width, int height, int depth) {
        GpuDevice device = RenderSystem.getDevice();
        int usage = DX12_USAGE_COPY_DST | DX12_USAGE_TEXTURE_BINDING | DX12_USAGE_VOLUME;
        GpuTexture tex = device.createTexture(path, usage, GpuFormat.RGBA8_UNORM, width, height, depth, 1);
        CommandEncoder encoder = device.createCommandEncoder();
        int sliceBytes = width * height * 4;
        for (int z = 0; z < depth; z++) {
            ByteBuffer buf = MemoryUtil.memAlloc(sliceBytes);
            try {
                buf.put(rgba, z * sliceBytes, sliceBytes).flip();
                encoder.writeToTexture(tex, buf, 0, z, 0, 0, width, height);
            } finally {
                MemoryUtil.memFree(buf);
            }
        }
        encoder.submit();
        return new Dx12Custom3DTexture(device, tex);
    }

    public static GpuTexture createTexture3D(
        String label,
        int pmUsage,
        GpuFormat format,
        int width,
        int height,
        int depth,
        int mipLevels
    ) {
        int dx12Usage = (pmUsage & ~PM_USAGE_TEXTURE_3D) | DX12_USAGE_VOLUME;
        return RenderSystem.getDevice().createTexture(label, dx12Usage, format, width, height, depth, mipLevels);
    }

    public static GpuSampler createSampler3D(
        AddressMode u,
        AddressMode v,
        AddressMode w,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod
    ) {
        return RenderSystem.getDevice().createSampler(u, v, minFilter, magFilter, maxAnisotropy, maxLod);
    }

    public static Object createUnsupportedLiquidAvailability() {
        try {
            Constructor<?> ctor = availabilityCtor;
            if (ctor == null) {
                Class<?> cls = Class.forName(
                    "net.diebuddies.physics.liquid.compute.LiquidComputeSupport$Availability");
                ctor = cls.getConstructor(boolean.class, String.class);
                availabilityCtor = ctor;
            }
            return ctor.newInstance(
                Boolean.FALSE,
                "Liquid compute shaders are not yet implemented on the DirectX 12 backend");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class Dx12Custom3DTexture extends AbstractTexture {
        private Dx12Custom3DTexture(GpuDevice device, GpuTexture texture) {
            this.texture = texture;
            this.textureView = device.createTextureView(texture);
        }
    }
}
