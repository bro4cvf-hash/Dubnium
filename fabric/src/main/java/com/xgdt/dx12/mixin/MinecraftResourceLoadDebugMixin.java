package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.xgdt.dx12.dx12.ReloadInvalidationHook;
import com.xgdt.dx12.terrain.GpuTerrainMaterialClassifier;
import java.util.List;
import net.minecraft.client.GameLoadCookie;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Injected at Minecraft.onResourceLoadFinished() and onGameLoadFinished()
 * to log when resource loading completes and the initial screen is shown.
 */
@Mixin(Minecraft.class)
public class MinecraftResourceLoadDebugMixin {

    private static final Logger DX12_LOGGER = LoggerFactory.getLogger("gl4dx12-terrain");
    private static boolean dx12_warnedClassifierError = false;

    @Inject(method = "onResourceLoadFinished", at = @At("HEAD"), remap = false)
    private void dx12_onResourceLoadFinishedDebug(GameLoadCookie loadCookie, CallbackInfo ci) {
        System.err.println("[dx12-debug] onResourceLoadFinished() called");
        System.err.flush();
        dx12_refreshTerrainMaterialClassifier((Minecraft) (Object) this);
        ReloadInvalidationHook.notifyResourceReload();
    }

    private static void dx12_refreshTerrainMaterialClassifier(Minecraft mc) {
        try {
            GpuTerrainMaterialClassifier.clearSnapshot();
            GpuTerrainMaterialClassifier.clearKnownOpaqueRects();

            AbstractTexture tex = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
            if (!(tex instanceof TextureAtlas atlas)) {
                return;
            }
            GpuTexture source = atlas.getTexture();
            if (source == null) {
                return;
            }
            int width = source.getWidth(0);
            int height = source.getHeight(0);
            if (width <= 0 || height <= 0 || (long) width * height > (long) Integer.MAX_VALUE / 4L) {
                return;
            }
            List<TextureAtlasSprite> sprites =
                ((TextureAtlasAccessor) (Object) atlas).gl4dx12$sprites();
            if (sprites == null || sprites.isEmpty()) {
                return;
            }

            // Initialize to alpha=0 so padding and non-opaque sprites conservatively stay cutout.
            int[] atlasPixels = new int[width * height];
            int opaqueSprites = 0;
            for (TextureAtlasSprite sprite : sprites) {
                if (sprite == null || sprite.contents() == null) {
                    continue;
                }
                SpriteContents contents = sprite.contents();
                NativeImage image =
                    ((SpriteContentsAccessor) (Object) contents).gl4dx12$originalImage();
                if (image == null || image.isClosed() || !dx12_isImageFullyOpaque(image)) {
                    continue;
                }
                int ox = Math.max(0, Math.round(sprite.getU0() * width));
                int oy = Math.max(0, Math.round(sprite.getV0() * height));
                int x1 = Math.min(width, Math.round(sprite.getU1() * width));
                int y1 = Math.min(height, Math.round(sprite.getV1() * height));
                if (x1 <= ox || y1 <= oy) {
                    continue;
                }
                for (int y = oy; y < y1; y++) {
                    int row = y * width;
                    for (int x = ox; x < x1; x++) {
                        atlasPixels[row + x] = 0xFF000000;
                    }
                }
                opaqueSprites++;
            }
            if (opaqueSprites > 0) {
                GpuTerrainMaterialClassifier.updateAtlasSnapshot(atlasPixels, width, height);
                DX12_LOGGER.info("[terrain] Updated atlas opacity snapshot: {}x{}, opaqueSprites={}/{}",
                    width, height, opaqueSprites, sprites.size());
            }
        } catch (Throwable t) {
            if (!dx12_warnedClassifierError) {
                dx12_warnedClassifierError = true;
                DX12_LOGGER.warn("[terrain] Failed to snapshot block atlas opacity; keeping conservative cutout path", t);
            }
        }
    }

    /** Returns true only if every pixel across all animation frames has alpha == 255. */
    private static boolean dx12_isImageFullyOpaque(NativeImage image) {
        int imgW = image.getWidth();
        int imgH = image.getHeight();
        if (imgW <= 0 || imgH <= 0) {
            return false;
        }
        int[] pixels = null;
        try {
            pixels = image.getPixels();
        } catch (Throwable ignored) {
            // Fall back to getPixel for non-RGBA formats.
        }
        if (pixels != null) {
            int count = imgW * imgH;
            if (pixels.length < count) {
                return false;
            }
            for (int i = 0; i < count; i++) {
                if (((pixels[i] >>> 24) & 0xFF) != 255) {
                    return false;
                }
            }
            return true;
        }
        for (int y = 0; y < imgH; y++) {
            for (int x = 0; x < imgW; x++) {
                if (((image.getPixel(x, y) >>> 24) & 0xFF) != 255) {
                    return false;
                }
            }
        }
        return true;
    }

    @Inject(method = "onGameLoadFinished", at = @At("HEAD"), remap = false)
    private void dx12_onGameLoadFinishedDebug(GameLoadCookie cookie, CallbackInfo ci) {
        System.err.println("[dx12-debug] onGameLoadFinished() called — gameLoadFinished flips to true");
        System.err.flush();
        try {
            if (com.xgdt.dx12.dx12.Dx12Device.sharedEncoder() != null) {
                com.xgdt.dx12.terrain.GpuTerrainManager.getInstance().ensureInitialized();
                com.xgdt.dx12.entity.GpuEntityManager.getInstance().ensureInitialized();
                com.xgdt.dx12.item.GpuItemManager.getInstance().ensureInitialized();
            }
        } catch (Throwable t) {
            System.err.println("[dx12-java] GPU engine pre-warm skipped: " + t.getMessage());
        }
    }
}
