package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.VectorInterner;
import java.util.Map;
import net.minecraft.client.resources.model.cuboid.CuboidFace;
import net.minecraft.client.resources.model.cuboid.CuboidModelElement;
import net.minecraft.client.resources.model.cuboid.CuboidRotation;
import net.minecraft.core.Direction;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Interns {@link CuboidModelElement} {@code from} and {@code to} {@link Vector3fc}
 * instances during model loading to reduce duplicate heap allocations.
 */
@Mixin(CuboidModelElement.class)
public abstract class VectorInternerMixin {

    @Shadow
    @Final
    @Mutable
    private Vector3fc from;

    @Shadow
    @Final
    @Mutable
    private Vector3fc to;

    @Inject(
        method = "<init>(Lorg/joml/Vector3fc;Lorg/joml/Vector3fc;Ljava/util/Map;Lnet/minecraft/client/resources/model/cuboid/CuboidRotation;Lnet/minecraft/core/Direction;I)V",
        at = @At("RETURN"),
        remap = false
    )
    private void dx12$internElementVectors(
        Vector3fc from,
        Vector3fc to,
        Map<Direction, CuboidFace> faces,
        CuboidRotation rotation,
        Direction shadeDirection,
        int lightEmission,
        CallbackInfo ci
    ) {
        if (!Dx12Config.getInstance().isVectorInterner()) {
            return;
        }
        this.from = VectorInterner.intern(this.from);
        this.to = VectorInterner.intern(this.to);
    }
}
