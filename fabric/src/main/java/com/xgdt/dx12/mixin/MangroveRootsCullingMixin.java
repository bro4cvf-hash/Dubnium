package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.BlockFaceCuller;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.MangroveRootsBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * MoreCulling-style interior face culling in {@link MangroveRootsBlock#skipRendering}.
 *
 * <p>Culls shared faces between touching mangrove roots blocks when their waterlogged state
 * matches, preserving visible silhouettes where dry and waterlogged roots meet.
 */
@Mixin(MangroveRootsBlock.class)
public abstract class MangroveRootsCullingMixin {

    @Inject(method = "skipRendering", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$cullMangroveRoots(
        BlockState state,
        BlockState adjacentState,
        Direction side,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (BlockFaceCuller.shouldCullMangroveRootsFace(state, adjacentState, side)) {
            cir.setReturnValue(true);
        }
    }
}
