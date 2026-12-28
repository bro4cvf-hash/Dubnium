package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.BlockEntityCullBox;
import com.xgdt.dx12.entity.StaticBlockEntityCache;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stores a flat {@code (AABB box, int epoch)} culling-box cache slot directly on
 * {@link BlockEntity} for fixed-bounds block entity renderers.
 *
 * <p>MC 26.2 note: {@code BlockEntityRenderer} is an interface without
 * {@code getRenderBoundingBox(BlockEntity)}; cache lookups go through
 * {@link BlockEntityCullBox#getOrCompute(BlockEntity, Object)} and invalidate
 * automatically whenever {@link BlockEntityCullBox#RENDERER_EPOCH} bumps.
 */
@Mixin(value = BlockEntity.class, remap = false)
public abstract class BlockEntityCullBoxMixin implements BlockEntityCullBox.Holder, StaticBlockEntityCache.EntryHolder {
    @Shadow
    protected Level level;

    @Unique
    private AABB dx12$cullBox;

    @Unique
    private int dx12$cullBoxEpoch;

    @Unique
    private volatile StaticBlockEntityCache.CachedEntry dx12$staticBeEntry;

    @Override
    @Unique
    public AABB dx12$getCachedCullBox() {
        return this.dx12$cullBox;
    }

    @Override
    @Unique
    public int dx12$getCachedCullBoxEpoch() {
        return this.dx12$cullBoxEpoch;
    }

    @Override
    @Unique
    public void dx12$setCachedCullBox(AABB box, int epoch) {
        this.dx12$cullBox = box;
        this.dx12$cullBoxEpoch = epoch;
    }

    @Override
    @Unique
    public StaticBlockEntityCache.CachedEntry dx12$getStaticBeEntry() {
        return this.dx12$staticBeEntry;
    }

    @Override
    @Unique
    public void dx12$setStaticBeEntry(StaticBlockEntityCache.CachedEntry entry) {
        this.dx12$staticBeEntry = entry;
    }

    @Inject(method = "setRemoved", at = @At("HEAD"))
    private void dx12$onSetRemoved(CallbackInfo ci) {
        if (this.level != null && this.level.isClientSide()) {
            StaticBlockEntityCache.CachedEntry e = this.dx12$staticBeEntry;
            if (e != null) {
                this.dx12$staticBeEntry = null;
                StaticBlockEntityCache.getInstance().onBlockEntityRemoved(e);
            }
        }
    }

    @Inject(method = "setBlockState", at = @At("HEAD"))
    private void dx12$onSetBlockState(CallbackInfo ci) {
        if (this.level != null && this.level.isClientSide()) {
            StaticBlockEntityCache.CachedEntry e = this.dx12$staticBeEntry;
            if (e != null) {
                this.dx12$staticBeEntry = null;
                StaticBlockEntityCache.getInstance().onBlockEntityRemoved(e);
            }
        }
    }
}
