package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.EnclosedFluidCuller;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Early-outs {@link FluidRenderer#tesselate} for fluid blocks enclosed on all 6 sides by the same
 * fluid (deep water, lava lakes, oceans).
 */
@Mixin(FluidRenderer.class)
public abstract class EnclosedFluidCullMixin {

    @Inject(method = "tesselate", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$skipEnclosedFluid(
        BlockAndTintGetter level,
        BlockPos pos,
        FluidRenderer.Output output,
        BlockState blockState,
        FluidState fluidState,
        CallbackInfo ci
    ) {
        if (EnclosedFluidCuller.shouldSkipEnclosedFluid(level, pos, fluidState)) {
            ci.cancel();
        }
    }
}
