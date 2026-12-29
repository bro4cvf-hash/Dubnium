package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.xgdt.dx12.dx12.BatchOrder;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 3C (Polydium MC 26.2 port): sorts contiguous opaque runs inside
 * {@code RenderTypeFeatureRenderer$Group} by pipeline identity hash right before
 * {@link RenderTypeFeatureRenderer#executeGroup} issues draws, preserving translucent barriers.
 */
@Mixin(value = RenderTypeFeatureRenderer.class, remap = false)
public abstract class BatchPipelineSortMixin {
    @Shadow
    @Final
    private List<?> groups;

    @Unique
    private static final VarHandle DX12_GROUP_CAN_REORDER;
    @Unique
    private static final VarHandle DX12_GROUP_DRAWS;
    @Unique
    private static final VarHandle DX12_GROUP_DRAW_RENDER_TYPES;

    static {
        VarHandle canReorder = null;
        VarHandle draws = null;
        VarHandle drawRenderTypes = null;
        try {
            Class<?> groupClass = Class.forName(
                "net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer$Group"
            );
            MethodHandles.Lookup lookup =
                MethodHandles.privateLookupIn(groupClass, MethodHandles.lookup());
            canReorder = lookup.findVarHandle(groupClass, "canReorder", boolean.class);
            draws = lookup.findVarHandle(groupClass, "draws", List.class);
            drawRenderTypes = lookup.findVarHandle(groupClass, "drawRenderTypes", List.class);
        } catch (Throwable ignored) {
            // Leave null to degrade safely to vanilla ordering.
        }
        DX12_GROUP_CAN_REORDER = canReorder;
        DX12_GROUP_DRAWS = draws;
        DX12_GROUP_DRAW_RENDER_TYPES = drawRenderTypes;
    }

    @Inject(
        method = "executeGroup(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Lnet/minecraft/client/renderer/oit/OitStage;Lcom/mojang/renderpearl/api/commands/RenderPass;ILjava/util/List;Z)V",
        at = @At("HEAD"),
        remap = false
    )
    @SuppressWarnings("unchecked")
    private void dx12$sortOpaqueBatchByPipeline(
        FeatureFrameContext context,
        OitStage oitStage,
        RenderPass renderPass,
        int groupIndex,
        List<?> submits,
        boolean sorted,
        CallbackInfo ci
    ) {
        if (sorted
            || DX12_GROUP_CAN_REORDER == null
            || DX12_GROUP_DRAWS == null
            || DX12_GROUP_DRAW_RENDER_TYPES == null
            || !BatchOrder.isEnabled()) {
            return;
        }
        if (groupIndex < 0 || groupIndex >= this.groups.size()) {
            return;
        }
        Object group = this.groups.get(groupIndex);
        if (group == null || !((boolean) DX12_GROUP_CAN_REORDER.get(group))) {
            return;
        }
        List<PreparedRenderType> drawRenderTypes =
            (List<PreparedRenderType>) DX12_GROUP_DRAW_RENDER_TYPES.get(group);
        List<?> draws = (List<?>) DX12_GROUP_DRAWS.get(group);
        BatchOrder.sortPreparedRenderTypeGroup(drawRenderTypes, draws);
    }
}
