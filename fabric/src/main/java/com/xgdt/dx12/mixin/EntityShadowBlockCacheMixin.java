package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.entity.EntityShadowBlockCache;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 2C: Single-tick cache for {@code EntityRenderer.extractShadowPiece} block lookups
 * backed by {@link EntityShadowBlockCache}.
 *
 * <p>MC 26.2 {@code EntityRenderer.extractShadowPiece} samples {@code pos.below()} from
 * {@code chunk.getBlockState}, checks {@code RenderShape.INVISIBLE}, samples
 * {@code level.getMaxLocalRawBrightness(pos)}, checks {@code isCollisionShapeFullBlock},
 * and calls {@code getShape}. Caching those per-block results for the current game tick
 * eliminates redundant lookups when multiple entities (or multiple frames within the same
 * tick) cast shadows onto the same block while preserving exact per-entity shadow geometry
 * and alpha falloff.
 */
@Mixin(EntityRenderer.class)
public abstract class EntityShadowBlockCacheMixin {

    @Inject(
            method = "extractShadowPiece(Lnet/minecraft/client/renderer/entity/state/EntityRenderState;Lnet/minecraft/world/level/Level;FLnet/minecraft/core/BlockPos$MutableBlockPos;Lnet/minecraft/world/level/chunk/ChunkAccess;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private void dx12_extractShadowPieceCached(
            EntityRenderState state,
            Level level,
            float shadowStrength,
            BlockPos.MutableBlockPos pos,
            ChunkAccess chunk,
            CallbackInfo ci) {
        if (!Dx12Config.getInstance().isEntityShadowCache()) {
            return;
        }

        long posKey = pos.asLong();
        EntityShadowBlockCache cache = EntityShadowBlockCache.INSTANCE;
        EntityShadowBlockCache.Entry entry = cache.get(level, posKey);

        if (entry == null) {
            BlockPos belowPos = pos.below();
            BlockState belowState = chunk.getBlockState(belowPos);
            if (belowState.getRenderShape() == RenderShape.INVISIBLE) {
                cache.putNone(level, posKey);
                ci.cancel();
                return;
            }
            int brightness = level.getMaxLocalRawBrightness(pos);
            if (brightness <= 3) {
                cache.putNone(level, posKey);
                ci.cancel();
                return;
            }
            if (!belowState.isCollisionShapeFullBlock(chunk, belowPos)) {
                cache.putNone(level, posKey);
                ci.cancel();
                return;
            }
            VoxelShape shape = belowState.getShape(chunk, belowPos);
            if (shape.isEmpty()) {
                cache.putNone(level, posKey);
                ci.cancel();
                return;
            }
            entry = cache.put(level, posKey, new EntityShadowBlockCache.Entry(shape, brightness));
        } else if (entry == EntityShadowBlockCache.NONE) {
            ci.cancel();
            return;
        }

        float strengthAtY = shadowStrength - (float) (state.y - (double) pos.getY()) * 0.5F;
        float alpha = Mth.clamp(
                strengthAtY * 0.5F * Lightmap.getBrightness(level.dimensionType(), entry.brightness()),
                0.0F,
                1.0F);
        float relX = (float) ((double) pos.getX() - state.x);
        float relY = (float) ((double) pos.getY() - state.y);
        float relZ = (float) ((double) pos.getZ() - state.z);
        state.shadowPieces.add(new EntityRenderState.ShadowPiece(
                relX, relY, relZ, (VoxelShape) entry.shape(), alpha));
        ci.cancel();
    }
}
