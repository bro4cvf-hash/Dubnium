package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.systems.RenderPassDescriptor;
import java.util.ArrayList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Phase 6B: Pre-sizes {@link RenderPassDescriptor#colorAttachments} to capacity 2 instead of
 * default empty {@code ArrayList} (avoids the {@code 0 -> 10} backing array allocation and copy
 * on every render pass descriptor).
 */
@Mixin(RenderPassDescriptor.class)
public class RenderPassDescriptorAllocMixin {
    @Redirect(
            method = "<init>(Ljava/util/function/Supplier;)V",
            at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
    )
    private ArrayList<?> dx12_sizedColorAttachments() {
        return new ArrayList<>(2);
    }
}
