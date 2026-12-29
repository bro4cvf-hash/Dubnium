package com.xgdt.dx12.mixin;

import com.xgdt.dx12.terrain.mixinhelp.PrepareChunkRendersState;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.texture.TextureManager;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 8A: replaces {@link LevelRenderer#prepareChunkRenders} with a low-allocation fast path:
 * <ul>
 *   <li>Reuses persistent {@code EnumMap}, per-layer bucket maps/lists, and {@code ChunkSectionInfo} list.</li>
 *   <li>Short-circuits {@code mesh.getSectionDraw(layer) == null} before calling {@code getRenderSectionSlice}.</li>
 *   <li>Uses indexed iteration over {@code visibleSections} (no {@code listIterator}).</li>
 *   <li>Caches {@code ChunkSectionLayer} array, vertex strides, {@code Util#getMillis()}, and uniform upload lambdas.</li>
 *   <li>Passes {@code modelViewMatrix} directly without per-section {@code new Matrix4f(modelViewMatrix)}.</li>
 * </ul>
 * Falls back to vanilla if any unexpected error occurs.
 */
@Mixin(LevelRenderer.class)
public class LevelRendererPrepareChunkPerfMixin {
    @Shadow
    @Final
    private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;

    @Shadow
    @Final
    private TextureManager textureManager;

    @Shadow
    private SectionRenderDispatcher sectionRenderDispatcher;

    @Unique
    private PrepareChunkRendersState dx12_prepareState;

    @Inject(method = {"prepareChunkRenders", "prepareChunkRendersIndirect"}, at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_prepareChunkRendersFast(
            Matrix4fc modelViewMatrix, boolean sortTranslucent, CallbackInfoReturnable<ChunkSectionsToRender> cir) {
        PrepareChunkRendersState state = this.dx12_prepareState;
        if (state == null) {
            state = new PrepareChunkRendersState();
            this.dx12_prepareState = state;
        }
        ChunkSectionsToRender result = state.prepare(
            modelViewMatrix, this.visibleSections, this.textureManager, this.sectionRenderDispatcher
        );
        if (result != null) {
            cir.setReturnValue(result);
        }
    }
}
