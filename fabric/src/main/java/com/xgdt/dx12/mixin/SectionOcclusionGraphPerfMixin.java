package com.xgdt.dx12.mixin;

import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates hot-path BlockPos allocations in {@link SectionOcclusionGraph} without
 * altering visibility/BFS results (100% crisp, hole-free rendering).
 *
 * <ul>
 *   <li>{@code runUpdates}: reuses a thread-local {@link BlockPos.MutableBlockPos} instead of
 *       allocating a new {@link BlockPos} via {@link BlockPos#containing(double, double, double)}
 *       on every raymarch step beyond 60 blocks. Verified that
 *       {@code ViewArea#getRenderSectionAt} -> {@code RotatingSectionStorage#getValueAt} only
 *       calls {@code SectionPos.asLong(BlockPos)} and never retains the reference.</li>
 *   <li>{@code lambda$initializeQueueForFullUpdate$0}: reuses a thread-local
 *       {@link BlockPos.MutableBlockPos} instead of allocating a new {@link BlockPos} via
 *       {@link SectionPos#center()} for every candidate section during full-update sorting.</li>
 * </ul>
 *
 * <p>Does not touch {@code update} (owned by {@link SectionOcclusionGraphProfMixin}) or
 * {@code getRelativeFrom} (owned by {@link SectionOcclusionGraphVerticalMixin}).
 */
@Mixin(SectionOcclusionGraph.class)
public class SectionOcclusionGraphPerfMixin {

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> DX12_RAYMARCH_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> DX12_SORT_CENTER_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    @Redirect(
        method = "runUpdates",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/core/BlockPos;containing(DDD)Lnet/minecraft/core/BlockPos;"
        ),
        remap = false
    )
    private BlockPos dx12$reuseRaymarchBlockPos(double x, double y, double z) {
        return DX12_RAYMARCH_POS.get().set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
    }

    @Redirect(
        method = "lambda$initializeQueueForFullUpdate$0",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/core/SectionPos;center()Lnet/minecraft/core/BlockPos;"
        ),
        remap = false
    )
    private static BlockPos dx12$reuseSortCenterPos(SectionPos pos) {
        return DX12_SORT_CENTER_POS.get().set(
                pos.minBlockX() + 8,
                pos.minBlockY() + 8,
                pos.minBlockZ() + 8
        );
    }
}
