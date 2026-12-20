package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.FullCubeShapeCanon;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Canonicalizes unit-cube {@link VoxelShape} arguments to {@link Shapes#block()} at the entry of
 * {@link Block#isShapeFullBlock(VoxelShape)}.
 */
@Mixin(Block.class)
public abstract class FullCubeShapeMixin {

    @ModifyVariable(
        method = "isShapeFullBlock",
        at = @At("HEAD"),
        argsOnly = true,
        ordinal = 0,
        remap = false
    )
    private static VoxelShape dx12$canonicalizeFullCube(VoxelShape shape) {
        return FullCubeShapeCanon.canonicalize(shape);
    }
}
