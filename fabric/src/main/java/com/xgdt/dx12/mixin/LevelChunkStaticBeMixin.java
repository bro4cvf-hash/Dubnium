package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.StaticBlockEntityCache;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Guarantees client-side static block entity cache invalidation on every chunk BE mutation
 * (removal, replacement, full chunk clear), even if {@code dx12$staticBeEntry} is null or
 * {@code LevelChunk.isInLevel()} is false.
 */
@Mixin(value = LevelChunk.class, remap = false)
public abstract class LevelChunkStaticBeMixin {
    @Shadow
    @Final
    Level level;

    @Inject(method = "removeBlockEntity", at = @At("HEAD"))
    private void dx12$onRemoveBlockEntity(BlockPos pos, CallbackInfo ci) {
        if (pos != null && this.level != null && this.level.isClientSide()) {
            StaticBlockEntityCache.getInstance().invalidatePosLater(pos.asLong());
        }
    }

    @Inject(method = "setBlockEntity", at = @At("HEAD"))
    private void dx12$onSetBlockEntity(BlockEntity blockEntity, CallbackInfo ci) {
        if (blockEntity != null && this.level != null && this.level.isClientSide()) {
            StaticBlockEntityCache.getInstance().invalidatePosLater(blockEntity.getBlockPos().asLong());
        }
    }

    @Inject(method = "clearAllBlockEntities", at = @At("HEAD"))
    private void dx12$onClearAllBlockEntities(CallbackInfo ci) {
        if (this.level != null && this.level.isClientSide()) {
            ChunkPos cp = ((LevelChunk) (Object) this).getPos();
            StaticBlockEntityCache.getInstance().evictChunkLater(cp.x(), cp.z());
        }
    }
}
