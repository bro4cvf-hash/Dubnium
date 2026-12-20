package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.StaticBlockEntityCache;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Evicts retained static block entity entries when a client chunk is dropped so unloaded chunks
 * release cached instance records immediately instead of saturating {@link StaticBlockEntityCache#MAX_ENTRIES}.
 */
@Mixin(ClientChunkCache.class)
public abstract class ClientChunkUnloadCacheMixin {

    @Inject(method = "drop", at = @At("HEAD"), remap = false)
    private void dx12$evictStaticBlockEntitiesOnDrop(ChunkPos pos, CallbackInfo ci) {
        if (pos != null) {
            StaticBlockEntityCache.getInstance().evictChunk(pos.x(), pos.z());
        }
    }
}
