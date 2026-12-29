package com.xgdt.dx12.mixin;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.xgdt.dx12.dx12.OutlineScissor;
import net.minecraft.client.renderer.PostPass;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Conservatively scissors vanilla {@code entity_outline} post-processing passes
 * (sobel, box blur H/V, and blit) to the projected bounding box of glowing entities.
 *
 * <p>Always restores scissor state in a {@code finally} block so no scissor leaks
 * into subsequent passes or draws. Automatically fails open to full-screen rendering
 * when disabled, when a shader pack is active, when a non-vanilla outline shader is
 * detected, or when any glowing entity straddles the near plane.
 */
@Mixin(value = PostPass.class, remap = false)
public class OutlineScissorMixin {

    @Shadow
    @Final
    private String name;

    @Shadow
    @Final
    private RenderPipeline pipeline;

    @Redirect(
        method = "lambda$addToFrame$1",
        at = @At(
            value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/RenderPass;draw(IIII)V"
        ),
        remap = false
    )
    private void dx12_scissorOutlinePostPass(
            RenderPass pass, int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
        OutlineScissor.Rect scissor;
        try {
            scissor = OutlineScissor.acquireForPostPass(this.name, this.pipeline);
        } catch (Throwable t) {
            scissor = null;
        }
        if (scissor == null) {
            pass.draw(vertexCount, instanceCount, firstVertex, firstInstance);
            return;
        }
        if (scissor.isEmpty()) {
            return;
        }
        pass.enableScissor(scissor.minX(), scissor.minY(), scissor.width(), scissor.height());
        try {
            pass.draw(vertexCount, instanceCount, firstVertex, firstInstance);
        } finally {
            pass.disableScissor();
        }
    }
}
