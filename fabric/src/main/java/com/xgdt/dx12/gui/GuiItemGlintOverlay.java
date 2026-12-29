package com.xgdt.dx12.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.special.SpecialModelRenderer;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.resources.Identifier;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;

/**
 * Helper for classifying stampable {@code GuiItemAtlas} items and coordinating the optional
 * split standard-2D enchantment glint overlay pass.
 *
 * <p><b>MC 26.2 Shader Verification:</b> Vanilla MC 26.2 ships {@code core/glint.vsh/fsh}
 * (single-texture, {@code Position+UV0}, unmasked) and {@code core/gui} /
 * {@code GUI_TEXTURED_PREMULTIPLIED_ALPHA} (single-texture {@code Sampler0},
 * {@code POSITION_TEX_COLOR}). There is no built-in dual-sampler silhouette-masked GUI glint
 * shader ({@code core/gui_item_glint_legacy}) in vanilla MC 26.2. To avoid inventing a missing
 * shader resource (runtime crash) or drawing an unmasked purple square over empty slot pixels,
 * {@link #isOverlayPipelineAvailable()} returns {@code false} until a dedicated dual-texture
 * glint shader asset is provided. When unavailable, standard foil stays baked in the atlas with
 * {@link GuiItemStampCache#FLAG_FOIL} and is still throttled by {@code GLINT_STEP_MS} +
 * {@code glintEpoch}.</p>
 */
public final class GuiItemGlintOverlay {

    private static final Identifier ENCHANTED_GLINT_ITEM_TEXTURE =
            Identifier.withDefaultNamespace("textures/misc/enchanted_glint_item.png");

    private static final double DEFAULT_GLINT_SPEED = 0.5;
    private static final double DEFAULT_GLINT_STRENGTH = 0.75;

    /**
     * Verified against MC 26.2 JAR: {@code core/gui_item_glint_legacy} is not present in vanilla.
     * Flip to {@code true} once the dual-texture silhouette-masked shader asset and pipeline are added.
     */
    private static final boolean OVERLAY_PIPELINE_AVAILABLE = false;

    private static final VarHandle ACTIVE_LAYER_COUNT;
    private static final VarHandle LAYERS;
    private static final VarHandle USES_BLOCK_LIGHT;
    private static final VarHandle SPECIAL_RENDERER;
    private static final VarHandle FOIL_TYPE;
    private static final VarHandle QUADS;
    private static final boolean HANDLES_OK;

    static {
        VarHandle activeLayerCount = null;
        VarHandle layers = null;
        VarHandle usesBlockLight = null;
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
            usesBlockLight = layerLookup.findVarHandle(layerClass, "usesBlockLight", boolean.class);
            specialRenderer = layerLookup.findVarHandle(
                    layerClass, "specialRenderer", SpecialModelRenderer.class);
            foilType = layerLookup.findVarHandle(
                    layerClass, "foilType", ItemStackRenderState.FoilType.class);
            quads = layerLookup.findVarHandle(layerClass, "quads", ItemQuads.class);
            ok = true;
        } catch (Throwable ignored) {
            ok = false;
        }
        ACTIVE_LAYER_COUNT = activeLayerCount;
        LAYERS = layers;
        USES_BLOCK_LIGHT = usesBlockLight;
        SPECIAL_RENDERER = specialRenderer;
        FOIL_TYPE = foilType;
        QUADS = quads;
        HANDLES_OK = ok;
    }

    private GuiItemGlintOverlay() {
    }

    public static boolean handlesAvailable() {
        return HANDLES_OK;
    }

    /**
     * Returns whether the silhouette-masked dual-texture GUI glint overlay pipeline is available.
     * Currently {@code false} on vanilla MC 26.2 because no masked GUI glint shader exists.
     */
    public static boolean isOverlayPipelineAvailable() {
        return OVERLAY_PIPELINE_AVAILABLE;
    }

    /**
     * Classifies an animated {@link ItemStackRenderState} into {@link GuiItemStampCache} bit flags.
     *
     * @return {@code -1} if the item is unstamped (special renderer, empty, or reflection unavailable);
     *         {@code 0} if no sprite/foil animation reason was found;
     *         otherwise a bitmask of {@code FLAG_SPRITE}, {@code FLAG_FOIL}, and/or {@code FLAG_GLINT}.
     */
    @SuppressWarnings("unchecked")
    public static int classifyReasons(ItemStackRenderState state) {
        if (!HANDLES_OK || state == null) {
            return -1;
        }
        try {
            int count = (int) ACTIVE_LAYER_COUNT.get(state);
            if (count <= 0) {
                return -1;
            }
            ItemStackRenderState.LayerRenderState[] layers =
                    (ItemStackRenderState.LayerRenderState[]) LAYERS.get(state);
            if (layers == null || layers.length < count) {
                return -1;
            }

            boolean hasAnimatedSprite = false;
            boolean hasStandardFoil = false;
            boolean hasSpecialFoil = false;
            boolean usesBlockLight = false;

            for (int i = 0; i < count; i++) {
                ItemStackRenderState.LayerRenderState layer = layers[i];
                if (layer == null) {
                    return -1;
                }
                if (SPECIAL_RENDERER.get(layer) != null) {
                    return -1;
                }
                if ((boolean) USES_BLOCK_LIGHT.get(layer)) {
                    usesBlockLight = true;
                }
                ItemQuads itemQuads = (ItemQuads) QUADS.get(layer);
                List<BakedQuad> quads = itemQuads != null ? itemQuads.all() : null;
                if (!hasAnimatedSprite && quads != null) {
                    for (int q = 0, n = quads.size(); q < n; q++) {
                        BakedQuad quad = quads.get(q);
                        if (quad != null && quad.materialInfo() != null) {
                            TextureAtlasSprite sprite = quad.materialInfo().sprite();
                            if (sprite != null && sprite.isAnimated()) {
                                hasAnimatedSprite = true;
                                break;
                            }
                        }
                    }
                }
                ItemStackRenderState.FoilType foil =
                        (ItemStackRenderState.FoilType) FOIL_TYPE.get(layer);
                if (foil == ItemStackRenderState.FoilType.STANDARD) {
                    hasStandardFoil = true;
                } else if (foil == ItemStackRenderState.FoilType.SPECIAL) {
                    hasSpecialFoil = true;
                }
            }

            int reasons = 0;
            if (hasAnimatedSprite) {
                reasons |= GuiItemStampCache.FLAG_SPRITE;
            }
            boolean hasAnyFoil = hasStandardFoil || hasSpecialFoil;
            if (hasAnyFoil) {
                boolean canSplit = !usesBlockLight
                        && hasStandardFoil
                        && !hasSpecialFoil
                        && Dx12Config.getInstance().isGuiItemGlintSplit()
                        && isOverlayPipelineAvailable();
                reasons |= canSplit ? GuiItemStampCache.FLAG_GLINT : GuiItemStampCache.FLAG_FOIL;
            }
            return reasons;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * Returns {@code true} if {@code state} qualifies for split standard 2D glint overlay rendering.
     */
    public static boolean canSplitGlint(ItemStackRenderState state) {
        int reasons = classifyReasons(state);
        return reasons >= 0 && (reasons & GuiItemStampCache.FLAG_GLINT) != 0;
    }

    /**
     * Temporarily strips {@link ItemStackRenderState.FoilType#STANDARD} from all active layers,
     * invokes {@code drawAction}, and restores the original foil types in a {@code finally} block.
     */
    public static void runWithoutStandardFoil(ItemStackRenderState state, Runnable drawAction) {
        if (!HANDLES_OK || state == null) {
            drawAction.run();
            return;
        }
        ItemStackRenderState.FoilType[] saved = null;
        ItemStackRenderState.LayerRenderState[] layers = null;
        int count = 0;
        try {
            count = (int) ACTIVE_LAYER_COUNT.get(state);
            layers = (ItemStackRenderState.LayerRenderState[]) LAYERS.get(state);
            if (layers != null && count > 0 && count <= layers.length) {
                for (int i = 0; i < count; i++) {
                    ItemStackRenderState.LayerRenderState layer = layers[i];
                    if (layer == null) {
                        continue;
                    }
                    ItemStackRenderState.FoilType foil =
                            (ItemStackRenderState.FoilType) FOIL_TYPE.get(layer);
                    if (foil == ItemStackRenderState.FoilType.STANDARD) {
                        if (saved == null) {
                            saved = new ItemStackRenderState.FoilType[count];
                        }
                        saved[i] = foil;
                        FOIL_TYPE.set(layer, ItemStackRenderState.FoilType.NONE);
                    }
                }
            }
            drawAction.run();
        } finally {
            if (saved != null && layers != null) {
                for (int i = 0; i < count; i++) {
                    if (saved[i] != null && layers[i] != null) {
                        FOIL_TYPE.set(layers[i], saved[i]);
                    }
                }
            }
        }
    }

    /**
     * Submits a glint overlay {@link GuiElementRenderState} right after the item blit when the
     * item uses {@link GuiItemStampCache#FLAG_GLINT} and the dual-texture overlay pipeline is ready.
     */
    public static void submitIfEligible(GuiRenderState renderState,
                                        GuiItemRenderState itemState,
                                        GuiItemAtlas.SlotView slotView) {
        if (!isOverlayPipelineAvailable()
                || renderState == null
                || itemState == null
                || slotView == null
                || !canSplitGlint(itemState.itemStackRenderState())) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        AbstractTexture glintTex = mc.getTextureManager().getTexture(ENCHANTED_GLINT_ITEM_TEXTURE);
        if (glintTex == null) {
            return;
        }
        TextureSetup setup = TextureSetup.doubleTexture(
                slotView.textureView(),
                RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST),
                glintTex.getTextureView(),
                RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR));
        int x0 = itemState.x();
        int y0 = itemState.y();
        // Uses RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA only as a placeholder until the
        // dual-texture silhouette-masked shader flips OVERLAY_PIPELINE_AVAILABLE to true.
        renderState.addBlitToCurrentLayer(new BlitRenderState(
                RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA,
                setup,
                itemState.pose(),
                x0, y0, x0 + 16, y0 + 16,
                slotView.u0(), slotView.u1(),
                slotView.v0(), slotView.v1(),
                -1,
                itemState.scissorArea(),
                null));
    }

    /**
     * Returns the current sprite tick: explicit {@link GuiItemStampCache#getTextureTick()} if a
     * {@code TextureManager#tick} hook is active, otherwise a 20 Hz wall-clock tick fallback.
     */
    public static long currentSpriteTick() {
        long explicit = GuiItemStampCache.getTextureTick();
        return explicit != 0L ? explicit : (System.currentTimeMillis() / 50L);
    }

    public static double readGlintSpeed() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                return mc.options.glintSpeed().get();
            }
        } catch (Throwable ignored) {
        }
        return DEFAULT_GLINT_SPEED;
    }

    public static double readGlintStrength() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                return mc.options.glintStrength().get();
            }
        } catch (Throwable ignored) {
        }
        return DEFAULT_GLINT_STRENGTH;
    }
}
