package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.BlockFaceCuller;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * MoreCulling-style same-type interior leaf face culling in {@link LeavesBlock#skipRendering}.
 *
 * <p>In MC 26.2 Fancy graphics ({@code cutoutLeaves = true}), vanilla renders all 6 faces of every
 * interior leaf block. Culling shared faces between two touching identical leaf blocks cuts hidden
 * interior leaf geometry inside forests while preserving crisp Fancy cutout edges on the outer
 * canopy layer. Toggleable via {@code -Ddx12.cullLeaves=false}.
 */
@Mixin(LeavesBlock.class)
public abstract class LeavesCullingMixin {

    @Inject(method = "skipRendering", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$cullInteriorSameTypeLeaves(
        BlockState state,
        BlockState adjacentState,
        Direction side,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (BlockFaceCuller.shouldCullLeafFace(state, adjacentState, side)) {
            cir.setReturnValue(true);
        }
    }
}
