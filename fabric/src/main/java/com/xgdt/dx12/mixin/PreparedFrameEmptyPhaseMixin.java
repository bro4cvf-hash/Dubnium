package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.List;
import java.util.Map;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Phase 6B: Skips {@code List.of().iterator()} and profiler lookup when a render phase has no
 * prepared groups in {@link FeatureRenderDispatcher.PreparedFrame#executePhase}.
 */
@Mixin(FeatureRenderDispatcher.PreparedFrame.class)
public class PreparedFrameEmptyPhaseMixin {
    @Shadow
    @Final
    private Map<FeatureRenderPhase<?>, List<?>> groupsByPhase;

    @Inject(
            method = "executePhase(Lnet/minecraft/client/renderer/feature/phase/FeatureRenderPhase;Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Lcom/mojang/renderpearl/api/commands/RenderPass;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dx12_skipEmptyPhase(
            FeatureRenderPhase<?> phase,
            FeatureFrameContext context,
            RenderPass renderPass,
            CallbackInfo ci) {
        List<?> groups = this.groupsByPhase.get(phase);
        if (groups == null || groups.isEmpty()) {
            ci.cancel();
        }
    }

    @Inject(
            method = "executePhase(Lnet/minecraft/client/renderer/feature/phase/FeatureRenderPhase;Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Lnet/minecraft/client/renderer/oit/OitStage;Lcom/mojang/renderpearl/api/commands/RenderPass;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dx12_skipEmptyOitPhase(
            FeatureRenderPhase<?> phase,
            FeatureFrameContext context,
            OitStage oitStage,
            RenderPass renderPass,
            CallbackInfo ci) {
        List<?> groups = this.groupsByPhase.get(phase);
        if (groups == null || groups.isEmpty()) {
            ci.cancel();
        }
    }
}
