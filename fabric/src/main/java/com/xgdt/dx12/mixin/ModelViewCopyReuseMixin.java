package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Item 3A: replaces per-frame {@link RenderSystem#getModelViewMatrixCopy()} allocations at the top
 * two Render-thread call sites with a 2-slot ping-pong {@link Matrix4f} pair.
 *
 * <p>MC 26.2 {@code DynamicUniformStorage.writeUniform} retains {@code lastUniform} (which holds
 * the {@link Matrix4f} reference directly) for adjacent-draw deduplication until {@code endFrame()}.
 * Checking equality against both slots before writing into the non-last-returned slot guarantees
 * the retained {@code lastUniform} matrix is never mutated in place even if a call site executes
 * multiple times in the same frame.
 */
public final class ModelViewCopyReuseMixin {
    private ModelViewCopyReuseMixin() {
    }

    @Mixin(value = QuadParticleFeatureRenderer.class, remap = false)
    public static class QuadParticleMvMixin {
        @Unique
        private final Matrix4f dx12_mvA = new Matrix4f();

        @Unique
        private final Matrix4f dx12_mvB = new Matrix4f();

        @Unique
        private Matrix4f dx12_lastMv;

        @Redirect(
                method = "finishPrepare(Lnet/minecraft/client/renderer/feature/FeatureFrameContext;)V",
                at = @At(
                        value = "INVOKE",
                        target = "Lcom/mojang/blaze3d/systems/RenderSystem;getModelViewMatrixCopy()Lorg/joml/Matrix4f;"),
                remap = false)
        private Matrix4f dx12_reuseModelViewCopy() {
            Matrix4f src = RenderSystem.getModelViewStack();
            if (src.equals(this.dx12_mvA)) {
                this.dx12_lastMv = this.dx12_mvA;
                return this.dx12_mvA;
            }
            if (src.equals(this.dx12_mvB)) {
                this.dx12_lastMv = this.dx12_mvB;
                return this.dx12_mvB;
            }
            Matrix4f dst = (this.dx12_lastMv == this.dx12_mvA) ? this.dx12_mvB : this.dx12_mvA;
            this.dx12_lastMv = dst;
            return dst.set(src);
        }
    }

    @Mixin(value = SkyRenderer.class, remap = false)
    public static class SkyDiscMvMixin {
        @Unique
        private final Matrix4f dx12_mvA = new Matrix4f();

        @Unique
        private final Matrix4f dx12_mvB = new Matrix4f();

        @Unique
        private Matrix4f dx12_lastMv;

        @Redirect(
                method = "renderSkyDisc(Lcom/mojang/renderpearl/api/commands/RenderPass;Lorg/joml/Vector3fc;)V",
                at = @At(
                        value = "INVOKE",
                        target = "Lcom/mojang/blaze3d/systems/RenderSystem;getModelViewMatrixCopy()Lorg/joml/Matrix4f;"),
                remap = false)
        private Matrix4f dx12_reuseModelViewCopy() {
            Matrix4f src = RenderSystem.getModelViewStack();
            if (src.equals(this.dx12_mvA)) {
                this.dx12_lastMv = this.dx12_mvA;
                return this.dx12_mvA;
            }
            if (src.equals(this.dx12_mvB)) {
                this.dx12_lastMv = this.dx12_mvB;
                return this.dx12_mvB;
            }
            Matrix4f dst = (this.dx12_lastMv == this.dx12_mvA) ? this.dx12_mvB : this.dx12_mvA;
            this.dx12_lastMv = dst;
            return dst.set(src);
        }
    }
}
