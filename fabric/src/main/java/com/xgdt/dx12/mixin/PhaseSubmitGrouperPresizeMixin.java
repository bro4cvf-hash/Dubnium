package com.xgdt.dx12.mixin;

import java.util.ArrayList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Item 3A: pre-sizes {@code FeatureRenderDispatcher$PhaseSubmitGrouper}'s per-feature and
 * per-phase {@link ArrayList} buckets to avoid repeated {@code ArrayList.grow()} allocations.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PhaseSubmitGrouper", remap = false)
public abstract class PhaseSubmitGrouperPresizeMixin {
    @Redirect(
            method = "lambda$addOrExtendGroup$0(Lnet/minecraft/client/renderer/feature/FeatureRendererType;)Ljava/util/List;",
            at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"),
            remap = false)
    private static ArrayList<?> dx12_presizeFeatureGroupList() {
        return new ArrayList<>(16);
    }

    @Redirect(
            method = "lambda$new$0(Lnet/minecraft/client/renderer/feature/phase/FeatureRenderPhase;)Ljava/util/List;",
            at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"),
            remap = false)
    private static ArrayList<?> dx12_presizePhaseGroupList() {
        return new ArrayList<>(32);
    }
}
