package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.IdleBlockEntityTicks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BaseSpawner;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.ChestLidController;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 2F: Skips settled client-side ticks for spawners and chest lids.
 *
 * <p>Registered mixins:
 * <ul>
 *   <li>{@code IdleBlockEntityTicksMixin} ({@link BaseSpawner#clientTick}, called directly by
 *       {@code SpawnerBlockEntity#clientTick})</li>
 *   <li>{@code IdleBlockEntityTicksMixin$ChestLidControllerMixin} ({@link ChestLidController#tickLid},
 *       called directly by {@code ChestBlockEntity#lidAnimateTick}, inherited by
 *       {@code TrappedChestBlockEntity}, and {@code EnderChestBlockEntity#lidAnimateTick};
 *       both {@code ChestBlock#getTicker} and {@code EnderChestBlock#getTicker} are client-side only)</li>
 * </ul>
 */
@Mixin(BaseSpawner.class)
public abstract class IdleBlockEntityTicksMixin {

    @Shadow
    private double spin;

    @Shadow
    private double oSpin;

    @Shadow
    private boolean isNearPlayer(Level level, BlockPos pos) {
        throw new AssertionError();
    }

    @Inject(method = "clientTick", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$skipIdleSpawnerTick(Level level, BlockPos pos, CallbackInfo ci) {
        if (level == null || !level.isClientSide() || !IdleBlockEntityTicks.isEnabled()) {
            return;
        }
        if (IdleBlockEntityTicks.isDoubleBitsEqual(this.oSpin, this.spin) && !this.isNearPlayer(level, pos)) {
            ci.cancel();
        }
    }

    @Mixin(ChestLidController.class)
    public abstract static class ChestLidControllerMixin {

        @Shadow
        private boolean shouldBeOpen;

        @Shadow
        private float openness;

        @Shadow
        private float oOpenness;

        @Inject(method = "tickLid", at = @At("HEAD"), cancellable = true, remap = false)
        private void dx12$skipIdleChestLidTick(CallbackInfo ci) {
            if (!IdleBlockEntityTicks.isChestTickSkipEnabled()) {
                return;
            }
            if (IdleBlockEntityTicks.isChestLidIdle(this.shouldBeOpen, this.oOpenness, this.openness)) {
                ci.cancel();
            }
        }
    }
}
