package com.xgdt.dx12.mixin;

import com.xgdt.dx12.terrain.SectionModuloMath;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Phase 2B: Replaces the two {@link Math#floorMod(int, int)} calls in
 * {@link RotatingSectionStorage#getValue(int, int, int)} with branchless/conditional-subtract
 * wrapping via {@link SectionModuloMath#wrapInRange(int, int, int, int)}.
 *
 * <p>Caches {@code minX}, {@code minZ}, {@code floorMod(minX, size)}, and
 * {@code floorMod(minZ, size)} whenever {@code repositionCenter} returns {@code true}.
 * Falls back to {@link Math#floorMod(int, int)} before the first reposition or on
 * extreme coordinates near {@link Integer#MIN_VALUE}/{@link Integer#MAX_VALUE}.
 */
@Mixin(RotatingSectionStorage.class)
public abstract class RotatingSectionStorageFastMixin {

    @Shadow(remap = false)
    @Final
    private int radius;

    @Shadow(remap = false)
    @Final
    private int sectionGridSizeXZ;

    @Unique
    private boolean dx12_cacheValid;

    @Unique
    private int dx12_minX;

    @Unique
    private int dx12_minZ;

    @Unique
    private int dx12_minXMod;

    @Unique
    private int dx12_minZMod;

    @Inject(
        method = "repositionCenter(Lnet/minecraft/core/SectionPos;)Z",
        at = @At("RETURN"),
        remap = false
    )
    private void dx12$onRepositionCenter(SectionPos center, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) {
            return;
        }
        int cx = center.x();
        int cz = center.z();
        int r = this.radius;
        int size = this.sectionGridSizeXZ;
        if (r < 0 || size <= 0
                || cx < Integer.MIN_VALUE + r || cx > Integer.MAX_VALUE - r
                || cz < Integer.MIN_VALUE + r || cz > Integer.MAX_VALUE - r) {
            this.dx12_cacheValid = false;
            return;
        }
        int minX = cx - r;
        int minZ = cz - r;
        this.dx12_minX = minX;
        this.dx12_minZ = minZ;
        this.dx12_minXMod = Math.floorMod(minX, size);
        this.dx12_minZMod = Math.floorMod(minZ, size);
        this.dx12_cacheValid = true;
    }

    @Redirect(
        method = "getValue(III)Lnet/minecraft/client/RotatingSectionStorage$Value;",
        at = @At(
            value = "INVOKE",
            target = "Ljava/lang/Math;floorMod(II)I",
            ordinal = 0
        ),
        remap = false
    )
    private int dx12$wrapX(int x, int size) {
        if (this.dx12_cacheValid && size == this.sectionGridSizeXZ) {
            return SectionModuloMath.wrapInRange(x, this.dx12_minX, this.dx12_minXMod, size);
        }
        return Math.floorMod(x, size);
    }

    @Redirect(
        method = "getValue(III)Lnet/minecraft/client/RotatingSectionStorage$Value;",
        at = @At(
            value = "INVOKE",
            target = "Ljava/lang/Math;floorMod(II)I",
            ordinal = 1
        ),
        remap = false
    )
    private int dx12$wrapZ(int z, int size) {
        if (this.dx12_cacheValid && size == this.sectionGridSizeXZ) {
            return SectionModuloMath.wrapInRange(z, this.dx12_minZ, this.dx12_minZMod, size);
        }
        return Math.floorMod(z, size);
    }
}
