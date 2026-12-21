package com.xgdt.dx12.mixin;

import com.xgdt.dx12.world.PrecipitationCache;
import com.xgdt.dx12.world.PrecipitationColumn;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Caches {@link ClientLevel#getPrecipitationAt(BlockPos)} using uniform-biome section arrays
 * and per-column {@link PrecipitationColumn} interval memoization.
 *
 * <p>Bytecode-verified against MC 26.2 {@code ClientLevel}:
 * <ul>
 *   <li>{@code getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;}</li>
 *   <li>{@code unload(Lnet/minecraft/world/level/chunk/LevelChunk;)V}</li>
 *   <li>{@code onChunkLoaded(Lnet/minecraft/world/level/ChunkPos;)V}</li>
 * </ul>
 * Automatically bypassed when seasonal mods ({@code sereneseasons}, {@code seasons}) are present.
 */
@Mixin(ClientLevel.class)
public abstract class PrecipitationCacheMixin {

    @Unique
    private static final Biome.Precipitation[] DX12_PRECIP_VALUES = Biome.Precipitation.values();

    @Unique
    private static final boolean DX12_SEASONAL_MODS = dx12$detectSeasonalMods();

    @Unique
    private static final PrecipitationCache<Biome> DX12_PRECIP_CACHE = new PrecipitationCache<>();

    @Shadow
    @Final
    private ClientChunkCache chunkSource;

    @Unique
    private static boolean dx12$detectSeasonalMods() {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            return loader.isModLoaded("sereneseasons") || loader.isModLoaded("seasons");
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Inject(
        method = "getPrecipitationAt(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/biome/Biome$Precipitation;",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private void dx12$cachedGetPrecipitationAt(BlockPos pos, CallbackInfoReturnable<Biome.Precipitation> cir) {
        if (DX12_SEASONAL_MODS || pos == null) {
            return;
        }
        ClientLevel self = (ClientLevel) (Object) this;
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        int chunkX = SectionPos.blockToSectionCoord(x);
        int chunkZ = SectionPos.blockToSectionCoord(z);
        if (!this.chunkSource.hasChunk(chunkX, chunkZ)) {
            cir.setReturnValue(Biome.Precipitation.NONE);
            return;
        }

        DX12_PRECIP_CACHE.ensureLevel(self);

        Holder<Biome> uniformHolder = dx12$uniformBiome(self, x, y, z);
        Biome biome = uniformHolder != null ? uniformHolder.value() : self.getBiome(pos).value();
        int seaLevel = self.getSeaLevel();
        int cached = DX12_PRECIP_CACHE.getPrecipitationOrdinal(biome, seaLevel, x, y, z);
        if (cached != PrecipitationColumn.UNKNOWN) {
            cir.setReturnValue(DX12_PRECIP_VALUES[cached]);
            return;
        }
        Biome.Precipitation result = biome.getPrecipitationAt(pos, seaLevel);
        DX12_PRECIP_CACHE.putPrecipitationOrdinal(
            biome,
            seaLevel,
            x,
            y,
            z,
            result.ordinal(),
            result == Biome.Precipitation.SNOW
        );
        cir.setReturnValue(result);
    }

    @Inject(
        method = "unload(Lnet/minecraft/world/level/chunk/LevelChunk;)V",
        at = @At("HEAD"),
        remap = false
    )
    private void dx12$invalidateUnloadedChunk(LevelChunk chunk, CallbackInfo ci) {
        if (chunk != null) {
            ChunkPos pos = chunk.getPos();
            DX12_PRECIP_CACHE.invalidateChunk(pos.x(), pos.z());
        }
    }

    @Inject(
        method = "onChunkLoaded(Lnet/minecraft/world/level/ChunkPos;)V",
        at = @At("HEAD"),
        remap = false
    )
    private void dx12$invalidateLoadedChunk(ChunkPos pos, CallbackInfo ci) {
        if (pos != null) {
            DX12_PRECIP_CACHE.invalidateChunk(pos.x(), pos.z());
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private Holder<Biome> dx12$uniformBiome(ClientLevel level, int blockX, int blockY, int blockZ) {
        int quartX = PrecipitationColumn.quart(blockX);
        int quartY = PrecipitationColumn.quart(blockY);
        int quartZ = PrecipitationColumn.quart(blockZ);
        int minQuartY = level.getMinY() >> 2;
        Holder<Biome> result = null;
        for (int corner = 0; corner < 4; corner++) {
            int cx = (quartX + (corner & 1)) >> 2;
            int cz = (quartZ + (corner >> 1)) >> 2;
            Object[] sections = DX12_PRECIP_CACHE.getOrComputeSections(cx, cz, () -> dx12$loadUniformSections(cx, cz));
            if (sections == null || sections.length == 0) {
                return null;
            }
            for (int qy = quartY; qy <= quartY + 1; qy++) {
                int idx = PrecipitationColumn.section(qy, minQuartY, sections.length);
                Object entry = sections[idx];
                if (entry == null) {
                    return null;
                }
                Holder<Biome> candidate = (Holder<Biome>) entry;
                if (result != null && candidate != result) {
                    return null;
                }
                result = candidate;
            }
        }
        return result;
    }

    @Unique
    private Object[] dx12$loadUniformSections(int chunkX, int chunkZ) {
        LevelChunk chunk = this.chunkSource.getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null) {
            return null;
        }
        LevelChunkSection[] chunkSections = chunk.getSections();
        Object[] uniform = new Object[chunkSections.length];
        for (int i = 0; i < chunkSections.length; i++) {
            PalettedContainerRO<Holder<Biome>> biomes = chunkSections[i].getBiomes();
            Holder<Biome> first = biomes.get(0, 0, 0);
            if (!biomes.maybeHas(b -> b != first)) {
                uniform[i] = first;
            }
        }
        return uniform;
    }
}
