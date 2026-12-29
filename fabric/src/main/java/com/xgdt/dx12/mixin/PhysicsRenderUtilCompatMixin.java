package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.compat.PhysicsModCompatHelper;
import java.util.OptionalDouble;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Native D3D12 3D texture &amp; sampler routing for Physics Mod 3.2.8+.
 */
@Pseudo
@Mixin(targets = "net.diebuddies.render.util.PhysicsRenderUtil", remap = false)
public abstract class PhysicsRenderUtilCompatMixin {

    @Invoker("readResourceOrFallback")
    private static byte[] dx12$readResourceOrFallback(String path, int width, int height, int depth) {
        throw new AssertionError();
    }

    @Invoker("expandRg8ToRgba8")
    private static byte[] dx12$expandRg8ToRgba8(byte[] data, int width, int height, int depth) {
        throw new AssertionError();
    }

    @Inject(method = "load3DTexture", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private static void dx12$load3DTexture(
        String path, int width, int height, int depth, CallbackInfoReturnable<AbstractTexture> cir
    ) {
        if (!PhysicsModCompatHelper.isDx12Active()) {
            return;
        }
        byte[] rg8 = dx12$readResourceOrFallback(path, width, height, depth);
        byte[] rgba = dx12$expandRg8ToRgba8(rg8, width, height, depth);
        cir.setReturnValue(PhysicsModCompatHelper.load3DTexture(path, rgba, width, height, depth));
    }

    @Inject(method = "createTexture3D", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private static void dx12$createTexture3D(
        String label, int usage, GpuFormat format, int width, int height, int depth, int mipLevels,
        CallbackInfoReturnable<GpuTexture> cir
    ) {
        if (!PhysicsModCompatHelper.isDx12Active()) {
            return;
        }
        cir.setReturnValue(
            PhysicsModCompatHelper.createTexture3D(label, usage, format, width, height, depth, mipLevels));
    }

    @Inject(method = "createSampler3D", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private static void dx12$createSampler3D(
        AddressMode u, AddressMode v, AddressMode w,
        FilterMode minFilter, FilterMode magFilter, int maxAnisotropy, OptionalDouble maxLod,
        CallbackInfoReturnable<GpuSampler> cir
    ) {
        if (!PhysicsModCompatHelper.isDx12Active()) {
            return;
        }
        cir.setReturnValue(
            PhysicsModCompatHelper.createSampler3D(u, v, w, minFilter, magFilter, maxAnisotropy, maxLod));
    }
}
