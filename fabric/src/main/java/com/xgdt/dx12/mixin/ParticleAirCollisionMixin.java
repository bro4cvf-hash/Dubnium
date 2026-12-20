package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.particle.ParticleAirCollision;
import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Skips vanilla block-collision iteration for airborne particles whose swept AABB lies entirely
 * within loaded air-only chunk sections.
 */
@Mixin(Entity.class)
public abstract class ParticleAirCollisionMixin {

    @Inject(
        method = "collideBoundingBox(Lnet/minecraft/world/phys/shapes/CollisionContext;Lnet/minecraft/world/phys/Vec3;Lnet/minecraft/world/phys/AABB;Lnet/minecraft/world/level/Level;Ljava/util/List;)Lnet/minecraft/world/phys/Vec3;",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private static void dx12$skipAirParticleCollision(
            CollisionContext context,
            Vec3 movement,
            AABB box,
            Level level,
            List<VoxelShape> potentialHits,
            CallbackInfoReturnable<Vec3> cir) {
        if (!Dx12Config.getInstance().isParticleAirCollision()) {
            return;
        }
        if (ParticleAirCollision.canSkipCollision(context, movement, box, level, potentialHits)) {
            cir.setReturnValue(movement);
        }
    }
}
