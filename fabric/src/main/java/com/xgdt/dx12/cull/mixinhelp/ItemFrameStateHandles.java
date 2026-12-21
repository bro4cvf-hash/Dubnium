package com.xgdt.dx12.cull.mixinhelp;

import it.unimi.dsi.fastutil.ints.IntList;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.function.BiPredicate;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.special.SpecialModelRenderer;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4fc;

/**
 * {@link VarHandle} snapshot copiers and item equality predicate for static item-frame caching.
 */
public final class ItemFrameStateHandles {

    public static final BiPredicate<Object, Object> ITEM_EQUALS =
        (cached, current) -> {
            if (!(cached instanceof ItemStack a) || !(current instanceof ItemStack b)) {
                return false;
            }
            if (a.isEmpty() && b.isEmpty()) {
                return true;
            }
            return ItemStack.isSameItemSameComponents(a, b);
        };

    public static final boolean HANDLES_READY;

    private static final VarHandle BM_PARTS;
    private static final VarHandle BM_TRANSFORM;
    private static final VarHandle BM_RENDER_TYPE;
    private static final VarHandle BM_SPECIAL;
    private static final VarHandle BM_SPECIAL_TRANSFORM;
    private static final VarHandle BM_TINTS;

    private static final VarHandle IS_DISPLAY_CTX;
    private static final VarHandle IS_ACTIVE_LAYERS;
    private static final VarHandle IS_ANIMATED;
    private static final VarHandle IS_OVERSIZED_GUI;
    private static final VarHandle IS_CACHED_BBOX;
    private static final VarHandle IS_LAYERS;

    static {
        VarHandle bmParts = null;
        VarHandle bmTransform = null;
        VarHandle bmRenderType = null;
        VarHandle bmSpecial = null;
        VarHandle bmSpecialTransform = null;
        VarHandle bmTints = null;

        VarHandle isDisplayCtx = null;
        VarHandle isActiveLayers = null;
        VarHandle isAnimated = null;
        VarHandle isOversizedGui = null;
        VarHandle isCachedBbox = null;
        VarHandle isLayers = null;

        boolean ready = false;
        try {
            MethodHandles.Lookup bmLookup =
                MethodHandles.privateLookupIn(BlockModelRenderState.class, MethodHandles.lookup());
            bmParts = bmLookup.findVarHandle(BlockModelRenderState.class, "modelParts", List.class);
            bmTransform = bmLookup.findVarHandle(BlockModelRenderState.class, "transformation", Matrix4fc.class);
            bmRenderType = bmLookup.findVarHandle(BlockModelRenderState.class, "renderType", RenderType.class);
            bmSpecial = bmLookup.findVarHandle(BlockModelRenderState.class, "specialRenderer", SpecialModelRenderer.class);
            bmSpecialTransform = bmLookup.findVarHandle(
                BlockModelRenderState.class, "specialRendererTransformation", Matrix4fc.class
            );
            bmTints = bmLookup.findVarHandle(BlockModelRenderState.class, "tintLayers", IntList.class);

            MethodHandles.Lookup isLookup =
                MethodHandles.privateLookupIn(ItemStackRenderState.class, MethodHandles.lookup());
            isDisplayCtx = isLookup.findVarHandle(ItemStackRenderState.class, "displayContext", ItemDisplayContext.class);
            isActiveLayers = isLookup.findVarHandle(ItemStackRenderState.class, "activeLayerCount", int.class);
            isAnimated = isLookup.findVarHandle(ItemStackRenderState.class, "animated", boolean.class);
            isOversizedGui = isLookup.findVarHandle(ItemStackRenderState.class, "oversizedInGui", boolean.class);
            isCachedBbox = isLookup.findVarHandle(ItemStackRenderState.class, "cachedModelBoundingBox", AABB.class);
            Class<?> layerArrayClass = Class.forName(
                "[Lnet.minecraft.client.renderer.item.ItemStackRenderState$LayerRenderState;"
            );
            isLayers = isLookup.findVarHandle(ItemStackRenderState.class, "layers", layerArrayClass);

            ready = true;
        } catch (Throwable ignored) {
            ready = false;
        }

        HANDLES_READY = ready;
        BM_PARTS = bmParts;
        BM_TRANSFORM = bmTransform;
        BM_RENDER_TYPE = bmRenderType;
        BM_SPECIAL = bmSpecial;
        BM_SPECIAL_TRANSFORM = bmSpecialTransform;
        BM_TINTS = bmTints;

        IS_DISPLAY_CTX = isDisplayCtx;
        IS_ACTIVE_LAYERS = isActiveLayers;
        IS_ANIMATED = isAnimated;
        IS_OVERSIZED_GUI = isOversizedGui;
        IS_CACHED_BBOX = isCachedBbox;
        IS_LAYERS = isLayers;
    }

    public static void copyBlockModel(BlockModelRenderState src, BlockModelRenderState dst) {
        BM_PARTS.set(dst, BM_PARTS.get(src));
        BM_TRANSFORM.set(dst, BM_TRANSFORM.get(src));
        BM_RENDER_TYPE.set(dst, BM_RENDER_TYPE.get(src));
        BM_SPECIAL.set(dst, BM_SPECIAL.get(src));
        BM_SPECIAL_TRANSFORM.set(dst, BM_SPECIAL_TRANSFORM.get(src));
        BM_TINTS.set(dst, BM_TINTS.get(src));
        dst.blockLightCoords = src.blockLightCoords;
    }

    public static void copyItemStack(ItemStackRenderState src, ItemStackRenderState dst) {
        IS_DISPLAY_CTX.set(dst, IS_DISPLAY_CTX.get(src));
        IS_ACTIVE_LAYERS.set(dst, (int) IS_ACTIVE_LAYERS.get(src));
        IS_ANIMATED.set(dst, (boolean) IS_ANIMATED.get(src));
        IS_OVERSIZED_GUI.set(dst, (boolean) IS_OVERSIZED_GUI.get(src));
        IS_CACHED_BBOX.set(dst, IS_CACHED_BBOX.get(src));
        IS_LAYERS.set(dst, IS_LAYERS.get(src));
    }

    private ItemFrameStateHandles() {
    }
}
