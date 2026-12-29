package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.xgdt.dx12.dx12.RenderPassDescriptorListPool;
import java.util.ArrayList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Phase 2: Reuses thread-local ring-pooled {@link ArrayList} instances for
 * {@link RenderPassDescriptor.Builder#colorAttachments} instead of allocating a new list per pass.
 */
@Mixin(RenderPassDescriptor.Builder.class)
public class RenderPassDescriptorAllocMixin {
    @Redirect(
            method = "<init>(Ljava/util/function/Supplier;)V",
            at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
    )
    private ArrayList<?> dx12_sizedColorAttachments() {
        return RenderPassDescriptorListPool.acquire();
    }
}
