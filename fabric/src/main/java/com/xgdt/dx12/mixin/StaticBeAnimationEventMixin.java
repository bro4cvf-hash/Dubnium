package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.StaticBlockEntitySectionSkip;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Discrete client-side animation event hooks for {@link StaticBlockEntitySectionSkip}.
 * Ensures opening chests, ender chests, shulker boxes, and ringing bells immediately
 * exit the O(sections) static BE skip path.
 */
@Mixin(value = ChestBlockEntity.class, remap = false)
public abstract class StaticBeAnimationEventMixin {
    @Inject(method = "triggerEvent", at = @At("HEAD"))
    private void dx12$onChestTriggerEvent(int id, int param, CallbackInfoReturnable<Boolean> cir) {
        if (id == 1) {
            StaticBlockEntitySectionSkip.onChestEvent((ChestBlockEntity) (Object) this);
        }
    }

    @Mixin(value = EnderChestBlockEntity.class, remap = false)
    public abstract static class EnderChestMixin {
        @Inject(method = "triggerEvent", at = @At("HEAD"))
        private void dx12$onEnderChestTriggerEvent(int id, int param, CallbackInfoReturnable<Boolean> cir) {
            if (id == 1) {
                StaticBlockEntitySectionSkip.onSimpleBeEvent((BlockEntity) (Object) this);
            }
        }
    }

    @Mixin(value = ShulkerBoxBlockEntity.class, remap = false)
    public abstract static class ShulkerBoxMixin {
        @Inject(method = "triggerEvent", at = @At("HEAD"))
        private void dx12$onShulkerTriggerEvent(int id, int param, CallbackInfoReturnable<Boolean> cir) {
            if (id == 1) {
                StaticBlockEntitySectionSkip.onSimpleBeEvent((BlockEntity) (Object) this);
            }
        }
    }

    @Mixin(value = BellBlockEntity.class, remap = false)
    public abstract static class BellMixin {
        @Inject(method = "triggerEvent", at = @At("HEAD"))
        private void dx12$onBellTriggerEvent(int id, int param, CallbackInfoReturnable<Boolean> cir) {
            if (id == 1) {
                StaticBlockEntitySectionSkip.onSimpleBeEvent((BlockEntity) (Object) this);
            }
        }

        @Inject(method = "onHit", at = @At("HEAD"))
        private void dx12$onBellHit(Direction dir, CallbackInfo ci) {
            StaticBlockEntitySectionSkip.onSimpleBeEvent((BlockEntity) (Object) this);
        }
    }
}
