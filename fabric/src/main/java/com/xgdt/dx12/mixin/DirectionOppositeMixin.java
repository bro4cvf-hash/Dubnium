package com.xgdt.dx12.mixin;

import net.minecraft.core.Direction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Fast O(1) {@link Direction#getOpposite()} lookup (VulkanMod port).
 *
 * <p>MC 26.2 delegates {@code getOpposite()} to {@code from3DDataValue(this.oppositeIndex)},
 * which performs an integer remainder ({@code irem}), {@code Mth.abs}, and an array length load.
 * Indexing {@code BY_3D_DATA[this.oppositeIndex]} directly produces the exact same result.
 * Uses {@code @Inject(HEAD, cancellable = true)} rather than {@code @Overwrite} for mod compatibility.
 */
@Mixin(Direction.class)
public class DirectionOppositeMixin {

    @Shadow
    @Final
    private static Direction[] BY_3D_DATA;

    @Shadow
    @Final
    private int oppositeIndex;

    @Inject(method = "getOpposite", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$fastOpposite(CallbackInfoReturnable<Direction> cir) {
        cir.setReturnValue(BY_3D_DATA[this.oppositeIndex]);
    }
}
