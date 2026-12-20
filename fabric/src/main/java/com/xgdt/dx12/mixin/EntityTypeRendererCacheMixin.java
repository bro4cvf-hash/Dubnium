package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.EntityRendererCacheHolder;
import net.minecraft.world.entity.EntityType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Wave 2A: Adds a single flat {@link EntityRendererCacheHolder.Entry} slot directly onto
 * {@link EntityType} so {@code EntityRenderDispatcher#getRenderer} can avoid repeated
 * {@code Map.get(EntityType)} hash lookups when {@code entityRendererCache} is enabled.
 */
@Mixin(value = EntityType.class, remap = false)
public abstract class EntityTypeRendererCacheMixin implements EntityRendererCacheHolder {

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
