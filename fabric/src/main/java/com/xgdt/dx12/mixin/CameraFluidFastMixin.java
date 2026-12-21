package com.xgdt.dx12.mixin;

import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Phase 6B: Allocation-free replacement for {@link Camera#getFluidInCamera()}.
 *
 * <p>Eliminates {@code Camera$NearPlane}, {@code Vec3[5]}, 4 corner {@code Vec3}s,
 * {@code Arrays.asList}, iterator, {@code position.add}, and {@code BlockPos.containing}
 * allocations per call using inline primitive math and a private {@link BlockPos.MutableBlockPos}.
 * Matches vanilla evaluation order and boundary comparisons identically for {@code WATER},
 * {@code LAVA}, {@code POWDER_SNOW}, and {@code NONE}.
 */
@Mixin(Camera.class)
public class CameraFluidFastMixin {
    @Shadow
    private boolean initialized;

    @Shadow
    private Level level;

    @Shadow
    private Vec3 position;

    @Shadow
    @Final
    private BlockPos.MutableBlockPos blockPosition;

    @Shadow
    @Final
    private Vector3f forwards;

    @Shadow
    @Final
    private Vector3f up;

    @Shadow
    @Final
    private Vector3f left;

    @Shadow
    @Final
    private Projection projection;

    @Shadow
    @Final
    private Minecraft minecraft;

    @Unique
    private final BlockPos.MutableBlockPos dx12_fluidProbePos = new BlockPos.MutableBlockPos();

    @Inject(
            method = "getFluidInCamera()Lnet/minecraft/world/level/material/FogType;",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dx12_fastGetFluidInCamera(CallbackInfoReturnable<FogType> cir) {
        if (!this.initialized) {
            cir.setReturnValue(FogType.NONE);
            return;
        }
        FluidState fluidState = this.level.getFluidState(this.blockPosition);
        if (fluidState.is(FluidTags.WATER)
                && this.position.y < (double) ((float) this.blockPosition.getY()
                        + fluidState.getHeight(this.level, this.blockPosition))) {
            cir.setReturnValue(FogType.WATER);
            return;
        }

        float fov = (float) this.minecraft.options.fov().get().intValue();
        double zNear = (double) this.projection.zNear();
        double aspect = (double) this.projection.width() / (double) this.projection.height();
        double halfHeight = Math.tan((double) (fov * 0.017453292f) / 2.0) * zNear;
        double halfWidth = halfHeight * aspect;

        double fx = (double) this.forwards.x * zNear;
        double fy = (double) this.forwards.y * zNear;
        double fz = (double) this.forwards.z * zNear;

        double lx = (double) this.left.x * halfWidth;
        double ly = (double) this.left.y * halfWidth;
        double lz = (double) this.left.z * halfWidth;

        double ux = (double) this.up.x * halfHeight;
        double uy = (double) this.up.y * halfHeight;
        double uz = (double) this.up.z * halfHeight;

        double px = this.position.x;
        double py = this.position.y;
        double pz = this.position.z;

        // 0: forward
        FogType result = dx12_checkFluidPoint(px + fx, py + fy, pz + fz);
        if (result != null) {
            cir.setReturnValue(result);
            return;
        }
        // 1: top-left (forward + up + left)
        result = dx12_checkFluidPoint(px + ((fx + ux) + lx), py + ((fy + uy) + ly), pz + ((fz + uz) + lz));
        if (result != null) {
            cir.setReturnValue(result);
            return;
        }
        // 2: top-right (forward + up - left)
        result = dx12_checkFluidPoint(px + ((fx + ux) - lx), py + ((fy + uy) - ly), pz + ((fz + uz) - lz));
        if (result != null) {
            cir.setReturnValue(result);
            return;
        }
        // 3: bottom-left (forward - up + left)
        result = dx12_checkFluidPoint(px + ((fx - ux) + lx), py + ((fy - uy) + ly), pz + ((fz - uz) + lz));
        if (result != null) {
            cir.setReturnValue(result);
            return;
        }
        // 4: bottom-right (forward - up - left)
        result = dx12_checkFluidPoint(px + ((fx - ux) - lx), py + ((fy - uy) - ly), pz + ((fz - uz) - lz));
        if (result != null) {
            cir.setReturnValue(result);
            return;
        }

        cir.setReturnValue(FogType.NONE);
    }

    @Unique
    private FogType dx12_checkFluidPoint(double x, double y, double z) {
        BlockPos.MutableBlockPos pos = this.dx12_fluidProbePos.set(x, y, z);
        FluidState fluid = this.level.getFluidState(pos);
        if (fluid.is(FluidTags.LAVA)) {
            if (y <= (double) (fluid.getHeight(this.level, pos) + (float) pos.getY())) {
                return FogType.LAVA;
            }
        } else if (this.level.getBlockState(pos).is(Blocks.POWDER_SNOW)) {
            return FogType.POWDER_SNOW;
        }
        return null;
    }
}
