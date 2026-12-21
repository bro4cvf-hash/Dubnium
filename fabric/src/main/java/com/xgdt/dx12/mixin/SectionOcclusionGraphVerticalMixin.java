package com.xgdt.dx12.mixin;

import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 放宽区块遮挡图的<b>垂直</b>遍历范围（按相机高度与世界高度动态计算）。
 *
 * <p>原版 {@code SectionOcclusionGraph.getRelativeFrom} 在向上/下找邻居 section 时，
 * 要求两个 section 的 Y 差不超过 {@link ViewArea#getViewDistance()}（视距，单位区块）。
 * 视距 2 时只有 2 个 section（32 格）：飞到高空或深洞时整片区块不会进入可见图。
 *
 * <p>这里不再无条件放大到 256 个 section，而是根据相机所在 section Y 与
 * {@link ViewArea#minSectionY()} / {@link ViewArea#maxSectionY()} 的最大距离加上少量余量
 * 动态计算垂直可达范围，并钳制在 {@code [viewDistance, 256]} 内。
 */
@Mixin(SectionOcclusionGraph.class)
public class SectionOcclusionGraphVerticalMixin {

    @Unique
    private static final int DX12_MAX_VERTICAL_REACH = 256;

    @Unique
    private static final int DX12_VERTICAL_MARGIN = 4;

    @Redirect(
        method = "getRelativeFrom",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/ViewArea;getViewDistance()I"
        ),
        remap = false
    )
    private int dx12$extendVerticalViewDistance(ViewArea viewArea) {
        int viewDist = viewArea.getViewDistance();
        int minSec = viewArea.minSectionY();
        int maxSec = viewArea.maxSectionY();
        SectionPos camPos = viewArea.getCameraSectionPos();
        int extraHeight;
        if (camPos == null) {
            extraHeight = Math.max(0, maxSec - minSec);
        } else {
            int camSecY = camPos.y();
            extraHeight = Math.max(Math.abs(camSecY - minSec), Math.abs(camSecY - maxSec));
        }
        int dynamicReach = extraHeight + DX12_VERTICAL_MARGIN;
        if (dynamicReach > DX12_MAX_VERTICAL_REACH) {
            dynamicReach = DX12_MAX_VERTICAL_REACH;
        }
        return Math.max(viewDist, dynamicReach);
    }
}
