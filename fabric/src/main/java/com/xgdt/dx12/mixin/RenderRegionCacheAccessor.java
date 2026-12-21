package com.xgdt.dx12.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Item 3A: exposes {@link RenderRegionCache}'s internal {@code sectionCopyCache} map so
 * {@link LevelExtractorPerfMixin} can clear it only when non-empty while reusing the cache instance.
 */
@Mixin(value = RenderRegionCache.class, remap = false)
public interface RenderRegionCacheAccessor {
    @Accessor("sectionCopyCache")
    Long2ObjectMap<?> dx12$getSectionCopyCache();
}
