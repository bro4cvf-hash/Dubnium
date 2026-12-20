package com.xgdt.dx12.mixin;

import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.TransientEntitySectionManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 14B: eliminates redundant {@code LongStream} / {@code Spliterator} / {@code Stream}
 * allocations in {@link TransientEntitySectionManager#startTicking} and {@code stopTicking}:
 * <ul>
 *   <li>If a chunk is already in {@code tickingChunks}, all of its sections are already
 *       {@code Visibility.TICKING} (guaranteed by {@code EntitySectionStorage}'s initial
 *       visibility lookup), so redundant {@code startTicking} calls return immediately.</li>
 *   <li>If a chunk is not in {@code tickingChunks}, all of its sections are already
 *       {@code Visibility.TRACKED}, so redundant {@code stopTicking} calls return immediately.</li>
 *   <li>If {@code sectionStorage.count() == 0}, skips stream setup entirely after updating
 *       {@code tickingChunks}.</li>
 * </ul>
 * Never pauses or alters ticking for any loaded entity or animation.
 */
@Mixin(TransientEntitySectionManager.class)
public class EntityLoadPerfMixin<T extends EntityAccess> {

    @Shadow
    @Final
    private LongSet tickingChunks;

    @Shadow
    @Final
    private EntitySectionStorage<T> sectionStorage;

    @Inject(method = "startTicking", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$fastStartTicking(ChunkPos pos, CallbackInfo ci) {
        long key = pos.pack();
        if (!this.tickingChunks.add(key) || this.sectionStorage.count() == 0) {
            ci.cancel();
        }
    }

    @Inject(method = "stopTicking", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$fastStopTicking(ChunkPos pos, CallbackInfo ci) {
        long key = pos.pack();
        if (!this.tickingChunks.remove(key) || this.sectionStorage.count() == 0) {
            ci.cancel();
        }
    }
}
