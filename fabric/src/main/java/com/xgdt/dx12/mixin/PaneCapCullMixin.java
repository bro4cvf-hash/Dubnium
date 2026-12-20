package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.PaneCapCuller;
import java.util.List;
import net.minecraft.client.renderer.block.dispatch.ModelState;
import net.minecraft.client.resources.model.ModelBaker;
import net.minecraft.client.resources.model.ModelDebugName;
import net.minecraft.client.resources.model.cuboid.CuboidModelElement;
import net.minecraft.client.resources.model.cuboid.UnbakedCuboidGeometry;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.client.resources.model.sprite.TextureSlots;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Strips invisible vanilla Y-axis cap elements from glass pane post and iron/copper bars post-ends
 * models during {@link UnbakedCuboidGeometry#bake}.
 */
@Mixin(UnbakedCuboidGeometry.class)
public abstract class PaneCapCullMixin {

    @Unique
    private static final ThreadLocal<Boolean> dx12$inFilteredBake =
        ThreadLocal.withInitial(() -> Boolean.FALSE);

    @Inject(
        method = "bake(Ljava/util/List;Lnet/minecraft/client/resources/model/sprite/TextureSlots;Lnet/minecraft/client/resources/model/ModelBaker;Lnet/minecraft/client/renderer/block/dispatch/ModelState;Lnet/minecraft/client/resources/model/ModelDebugName;)Lnet/minecraft/client/resources/model/geometry/QuadCollection;",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private static void dx12$filterPaneCaps(
        List<CuboidModelElement> elements,
        TextureSlots textureSlots,
        ModelBaker baker,
        ModelState state,
        ModelDebugName debugName,
        CallbackInfoReturnable<QuadCollection> cir
    ) {
        if (Boolean.TRUE.equals(dx12$inFilteredBake.get())) {
            return;
        }
        List<CuboidModelElement> filtered = PaneCapCuller.filterPaneCaps(elements, debugName);
        if (filtered == elements) {
            return;
        }
        dx12$inFilteredBake.set(Boolean.TRUE);
        try {
            cir.setReturnValue(UnbakedCuboidGeometry.bake(filtered, textureSlots, baker, state, debugName));
        } finally {
            dx12$inFilteredBake.set(Boolean.FALSE);
        }
    }
}
