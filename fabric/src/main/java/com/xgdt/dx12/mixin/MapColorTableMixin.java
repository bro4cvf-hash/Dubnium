package com.xgdt.dx12.mixin;

import com.xgdt.dx12.world.MapColorTable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Replaces per-pixel {@code MapColor.getColorFromPackedId(int)} calls inside MC 26.2 {@code
 * MapTextureManager$MapInstance.updateTextureIfNeeded()} with a 256-entry precomputed LUT lookup.
 */
@Mixin(targets = "net.minecraft.client.resources.MapTextureManager$MapInstance", remap = false)
public abstract class MapColorTableMixin {
    @Redirect(
            method = "updateTextureIfNeeded()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/material/MapColor;getColorFromPackedId(I)I"),
            remap = false)
    private int dx12$lookupMapColor(int packedId) {
        return MapColorTable.get(packedId);
    }
}
