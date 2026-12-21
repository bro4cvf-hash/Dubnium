package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.world.BiomeBlendCache;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ColorResolver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Replaces vanilla's {@code O(R^2)} {@link ClientLevel#getBlockTint} + {@code BlockTintCache}
 * locking path with {@link BiomeBlendCache} (separable sliding-window blur + cached OKLab).
 *
 * <p>Runs at priority {@code 500} (before default-priority {@code 1000} mods such as Better Biome
 * Blend) so DirectXmod supersedes them cleanly without crashing if installed.
 */
@Mixin(value = ClientLevel.class, priority = 500)
public abstract class ClientLevelBiomeBlendMixin {

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> DX12_SAMPLE_POS =
        ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    @Inject(
        method = "getBlockTint(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/ColorResolver;)I",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private void dx12$fastBiomeBlendTint(
        BlockPos pos,
        ColorResolver resolver,
        CallbackInfoReturnable<Integer> cir
    ) {
        Dx12Config cfg = Dx12Config.getInstance();
        if (!cfg.isBiomeBlendFast() || pos == null || resolver == null) {
            return;
        }
        int radius = cfg.getBiomeBlendRadius();
        if (radius <= 0) {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                radius = mc.options.biomeBlendRadius().get();
            }
        }
        ClientLevel self = (ClientLevel) (Object) this;
        BlockPos.MutableBlockPos cursor = DX12_SAMPLE_POS.get();
        int color = BiomeBlendCache.getColor(
            self,
            resolver,
            pos.getX(),
            pos.getY(),
            pos.getZ(),
            radius,
            cfg.isBiomeBlendOklab(),
            (wx, wy, wz) -> {
                cursor.set(wx, wy, wz);
                return resolver.getColor(self.getBiome(cursor).value(), wx, wz);
            }
        );
        cir.setReturnValue(0xFF000000 | color);
    }

    @Inject(
        method = "onChunkLoaded(Lnet/minecraft/world/level/ChunkPos;)V",
        at = @At("HEAD"),
        remap = false
    )
    private void dx12$invalidateBiomeBlendChunk(ChunkPos pos, CallbackInfo ci) {
        if (pos != null) {
            BiomeBlendCache.invalidateForChunk(pos.x(), pos.z());
        }
    }

    @Inject(
        method = "clearTintCaches()V",
        at = @At("HEAD"),
        remap = false
    )
    private void dx12$clearBiomeBlendCache(CallbackInfo ci) {
        BiomeBlendCache.invalidateAll();
    }
}
