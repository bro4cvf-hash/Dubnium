package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.xgdt.dx12.dx12.RenderThreadFast;
import net.minecraft.client.renderer.state.gui.GlyphRenderState;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Phase 6B: Reuses a per-thread scratch {@link Matrix4f} inside
 * {@link GlyphRenderState#buildVertices(VertexConsumer)}.
 *
 * <p>MC 26.2 allocates {@code new Matrix4f()} for every rendered glyph and passes it
 * synchronously into {@code TextRenderable.render(Matrix4fc, VertexConsumer, int, boolean)},
 * where {@code BakedSheetGlyph} only forwards it to {@code VertexConsumer.addVertex} without
 * retaining the reference.
 */
@Mixin(GlyphRenderState.class)
public class GlyphRenderStateMatrixMixin {
    @Unique
    private static final Matrix4f DX12_RENDER_GLYPH_MATRIX = new Matrix4f();

    @Unique
    private static final ThreadLocal<Matrix4f> DX12_GLYPH_MATRIX =
            ThreadLocal.withInitial(Matrix4f::new);

    @Redirect(
            method = "buildVertices(Lcom/mojang/blaze3d/vertex/VertexConsumer;)V",
            at = @At(value = "NEW", target = "()Lorg/joml/Matrix4f;")
    )
    private Matrix4f dx12_reuseGlyphMatrix() {
        Matrix4f matrix = RenderThreadFast.isRenderThread()
                ? DX12_RENDER_GLYPH_MATRIX
                : DX12_GLYPH_MATRIX.get();
        return matrix.identity();
    }
}
