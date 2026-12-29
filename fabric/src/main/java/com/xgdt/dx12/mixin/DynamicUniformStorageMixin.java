package com.xgdt.dx12.mixin;

import net.minecraft.client.renderer.DynamicGpuDataStorageMapped;
import net.minecraft.client.renderer.DynamicGpuDataStorageNonMapped;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin({DynamicGpuDataStorageMapped.class, DynamicGpuDataStorageNonMapped.class})
public abstract class DynamicUniformStorageMixin {
    private static final int MIN_INITIAL_CAPACITY = 128;

    @ModifyVariable(
        method = "<init>",
        at = @At("HEAD"),
        argsOnly = true,
        ordinal = 2,
        remap = false
    )
    private static int dx12$bumpInitialCapacity(int initialCapacity) {
        return Math.max(initialCapacity, MIN_INITIAL_CAPACITY);
    }
}
