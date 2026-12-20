package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.EntityRendererCacheHolder;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Wave 2A: Adds a single flat {@link EntityRendererCacheHolder.Entry} slot directly onto
 * {@link BlockEntityType} so {@code BlockEntityRenderDispatcher#getRenderer} can avoid repeated
 * {@code Map.get(BlockEntityType)} hash lookups when {@code entityRendererCache} is enabled.
 */
@Mixin(value = BlockEntityType.class, remap = false)
public abstract class BlockEntityTypeRendererCacheMixin implements EntityRendererCacheHolder {

    @Unique
    private volatile Entry dx12$rendererCache;

    @Override
    @Unique
    public Entry getDx12RendererCache() {
        return this.dx12$rendererCache;
    }

    @Override
    @Unique
    public void setDx12RendererCache(Entry entry) {
        this.dx12$rendererCache = entry;
    }
}
