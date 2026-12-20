package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.textures.GpuTextureView;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.gui.GuiItemStampCache;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.item.TrackingItemStackRenderState;
import net.minecraft.client.renderer.special.SpecialModelRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;

/**
 * Throttles redraws of foil/glint-only animated items in {@link GuiItemAtlas} using
 * {@link GuiItemStampCache}.
 *
 * <p>Verified MC 26.2 bytecode contract ({@code DynamicAtlasAllocator}):
 * <ul>
 *   <li>Vanilla calls {@code allocator.getOrAllocate(state.getModelIdentity(), state.isAnimated())}.</li>
 *   <li>{@code endFrame()} calls {@code freeSlotIf((k, s) -> s.discardAfterFrame)}, so animated slots
 *       with {@code discardAfterFrame = true} are freed and can be recycled/overwritten next frame.</li>
 *   <li>For stampable animated items (no {@code SpecialModelRenderer} and no animated sprite quads),
 *       we pass {@code discardAfterFrame = false} so the slot's pixels remain intact while cached,
 *       and explicitly redraw with {@code clear = true} whenever the quantized stamp changes or the
 *       allocator marks the slot {@code EMPTY}/{@code STALE}.</li>
 *   <li>Unstamped animated items (special renderers, animated sprite textures such as dynamic
 *       textures, compass/clock variants) fall back to vanilla {@code discardAfterFrame = true}.</li>
 * </ul>
 * </p>
 */
@Mixin(GuiItemAtlas.class)
public abstract class GuiItemAtlasStampMixin {

    @Shadow @Final private DynamicAtlasAllocator<Object> allocator;
    @Shadow @Final private int textureSize;
    @Shadow @Final private int slotTextureSize;
    @Shadow @Final private GpuTextureView textureView;

    @Shadow
    protected abstract void drawToSlot(int x, int y, boolean clear, ItemStackRenderState state);

    @Unique
    private final GuiItemStampCache dx12$stampCache = new GuiItemStampCache();

    @Unique
    private static final VarHandle DX12$ACTIVE_LAYER_COUNT;
    @Unique
    private static final VarHandle DX12$LAYERS;
    @Unique
    private static final VarHandle DX12$SPECIAL_RENDERER;
    @Unique
    private static final VarHandle DX12$FOIL_TYPE;
    @Unique
    private static final VarHandle DX12$QUADS;
    @Unique
    private static final boolean DX12$HANDLES_OK;

    static {
        VarHandle activeLayerCount = null;
        VarHandle layers = null;
        VarHandle specialRenderer = null;
        VarHandle foilType = null;
        VarHandle quads = null;
        boolean ok = false;
        try {
            MethodHandles.Lookup stateLookup =
                    MethodHandles.privateLookupIn(ItemStackRenderState.class, MethodHandles.lookup());
            activeLayerCount = stateLookup.findVarHandle(
                    ItemStackRenderState.class, "activeLayerCount", int.class);
            layers = stateLookup.findVarHandle(
                    ItemStackRenderState.class, "layers", ItemStackRenderState.LayerRenderState[].class);
            Class<?> layerClass = ItemStackRenderState.LayerRenderState.class;
            MethodHandles.Lookup layerLookup =
                    MethodHandles.privateLookupIn(layerClass, MethodHandles.lookup());
            specialRenderer = layerLookup.findVarHandle(
                    layerClass, "specialRenderer", SpecialModelRenderer.class);
            foilType = layerLookup.findVarHandle(
                    layerClass, "foilType", ItemStackRenderState.FoilType.class);
            quads = layerLookup.findVarHandle(
                    layerClass, "quads", List.class);
            ok = true;
        } catch (Throwable ignored) {
            ok = false;
        }
        DX12$ACTIVE_LAYER_COUNT = activeLayerCount;
        DX12$LAYERS = layers;
        DX12$SPECIAL_RENDERER = specialRenderer;
        DX12$FOIL_TYPE = foilType;
        DX12$QUADS = quads;
        DX12$HANDLES_OK = ok;
    }

    @Inject(method = "getOrUpdate", at = @At("HEAD"), cancellable = true)
    private void dx12$getOrUpdateStamped(TrackingItemStackRenderState state,
                                         CallbackInfoReturnable<GuiItemAtlas.SlotView> cir) {
        if (!DX12$HANDLES_OK || !state.isAnimated() || !Dx12Config.getInstance().isGuiItemStampThrottle()) {
            return;
        }

        if (!dx12$isStampableWithFoil(state)) {
            // Unstamped animated item (special renderer, animated sprite, empty/unknown, or no foil):
            // fall through to vanilla so it gets discardAfterFrame = true and redraws every frame.
            return;
        }

        Object key = state.getModelIdentity();
        if (key == null) {
            return;
        }

        // Keep the slot alive across endFrame() (discardAfterFrame = false) so pixels remain intact.
        DynamicAtlasAllocator.Slot slot = this.allocator.getOrAllocate(key, false);
        if (slot == null) {
            cir.setReturnValue(null);
            return;
        }

        long stamp = GuiItemStampCache.computeStamp(System.currentTimeMillis(), 0, true);
        DynamicAtlasAllocator.SlotState slotState = slot.state();
        boolean stampDirty = this.dx12$stampCache.shouldRedraw(key, stamp);

        if (slotState == DynamicAtlasAllocator.SlotState.EMPTY) {
            this.drawToSlot(slot.x(), slot.y(), false, state);
        } else if (slotState == DynamicAtlasAllocator.SlotState.STALE || stampDirty) {
            this.drawToSlot(slot.x(), slot.y(), true, state);
        }

        float slotUv = (float) this.slotTextureSize / (float) this.textureSize;
        float u0 = (float) slot.x() * slotUv;
        float v0 = 1.0f - (float) slot.y() * slotUv;
        cir.setReturnValue(new GuiItemAtlas.SlotView(this.textureView, u0, v0, u0 + slotUv, v0 - slotUv));
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void dx12$clearStampCacheOnClose(CallbackInfo ci) {
        this.dx12$stampCache.clear();
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static boolean dx12$isStampableWithFoil(ItemStackRenderState state) {
        try {
            int count = (int) DX12$ACTIVE_LAYER_COUNT.get(state);
            if (count <= 0) {
                return false;
            }
            ItemStackRenderState.LayerRenderState[] layers =
                    (ItemStackRenderState.LayerRenderState[]) DX12$LAYERS.get(state);
            if (layers == null || layers.length < count) {
                return false;
            }
            boolean hasFoil = false;
            for (int i = 0; i < count; i++) {
                ItemStackRenderState.LayerRenderState layer = layers[i];
                if (layer == null) {
                    return false;
                }
                if (DX12$SPECIAL_RENDERER.get(layer) != null) {
                    return false;
                }
                List<BakedQuad> quads = (List<BakedQuad>) DX12$QUADS.get(layer);
                if (quads != null) {
                    for (int q = 0, n = quads.size(); q < n; q++) {
                        BakedQuad quad = quads.get(q);
                        if (quad != null && quad.materialInfo() != null) {
                            TextureAtlasSprite sprite = quad.materialInfo().sprite();
                            if (sprite != null && sprite.isAnimated()) {
                                return false;
                            }
                        }
                    }
                }
                if (!hasFoil) {
                    ItemStackRenderState.FoilType foil =
                            (ItemStackRenderState.FoilType) DX12$FOIL_TYPE.get(layer);
                    if (foil != null && foil != ItemStackRenderState.FoilType.NONE) {
                        hasFoil = true;
                    }
                }
            }
            return hasFoil;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
