package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.BlockFaceCuller;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Fast-path face culling in {@link Block#shouldRenderFace(BlockState, BlockState, Direction)}.
 *
 * <p>In MC 26.2, {@code BlockStateBase#initCache} sets {@code occlusionShapesByFace} to
 * {@code FULL_BLOCK_OCCLUSION_SHAPES} (all {@code Shapes.block()}) whenever
 * {@code solidRender == true}. Checking {@code neighborState.isSolidRender()} at {@code HEAD}
 * short-circuits full solid-opaque neighbor pairs with a single boolean field read, avoiding
 * {@code Direction.getOpposite()}, array lookup, {@code skipRendering}, and {@code OCCLUSION_CACHE}.
 */
@Mixin(Block.class)
public abstract class BlockFaceCullingMixin {

    @Inject(method = "shouldRenderFace", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dx12$fastCullFace(
        BlockState state,
        BlockState neighborState,
        Direction direction,
        CallbackInfoReturnable<Boolean> cir
    ) {
        if (!BlockFaceCuller.ENABLE_FACE_CULLING) {
            return;
        }
        if (neighborState.isSolidRender()) {
            cir.setReturnValue(false);
            return;
        }
        if (BlockFaceCuller.shouldCullNonSolidFace(state, neighborState, direction)) {
            cir.setReturnValue(false);
        }
    }
}
