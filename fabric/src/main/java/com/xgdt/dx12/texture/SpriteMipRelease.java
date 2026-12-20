package com.xgdt.dx12.texture;

import com.mojang.blaze3d.platform.NativeImage;
import com.xgdt.dx12.config.Dx12Config;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

/**
 * Releases CPU-side {@link NativeImage} mip levels {@code [1..n-1]} on non-animated
 * sprites after {@code TextureAtlas#upload} finishes uploading initial contents to the GPU.
 *
 * <p>Animated sprites are intentionally skipped so animation updates can never observe
 * closed {@link NativeImage} buffers. Level {@code 0} is retained because
 * {@link SpriteContents#uploadFirstFrame} and atlas diagnostics may still reference it;
 * replacing {@code byMipLevel} with {@code {levels[0]}} also prevents double-close in
 * {@link SpriteContents#close()}.
 */
public final class SpriteMipRelease {
    private static final VarHandle VH_BY_MIP_LEVEL;
    private static final boolean REFLECTION_READY;

    static {
        VarHandle vh = null;
        boolean ready = false;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(
                SpriteContents.class, MethodHandles.lookup()
            );
            vh = lookup.findVarHandle(SpriteContents.class, "byMipLevel", NativeImage[].class);
            ready = true;
        } catch (Throwable t) {
            System.err.println("[dx12-sprite-mip-release] VarHandle init failed: " + t);
        }
        VH_BY_MIP_LEVEL = vh;
        REFLECTION_READY = ready;
    }

    private SpriteMipRelease() {}

    /**
     * Closes {@code byMipLevel[1..n-1]} for all non-animated sprites in {@code sprites}
     * and replaces each array with {@code new NativeImage[] { levels[0] }}.
     *
     * @return number of closed mip-level {@link NativeImage} instances
     */
    public static int releaseNonAnimatedMipLevels(List<TextureAtlasSprite> sprites) {
        if (!REFLECTION_READY || sprites == null || sprites.isEmpty()) {
            return 0;
        }
        if (!Dx12Config.getInstance().isSpriteMipRelease()) {
            return 0;
        }
        int released = 0;
        for (int i = 0, len = sprites.size(); i < len; i++) {
            TextureAtlasSprite sprite = sprites.get(i);
            if (sprite == null || sprite.isAnimated()) {
                continue;
            }
            SpriteContents contents = sprite.contents();
            if (contents == null) {
                continue;
            }
            NativeImage[] levels = (NativeImage[]) VH_BY_MIP_LEVEL.get(contents);
            if (levels == null || levels.length <= 1 || levels[0] == null) {
                continue;
            }
            for (int mip = 1; mip < levels.length; mip++) {
                NativeImage img = levels[mip];
                if (img != null) {
                    try {
                        img.close();
                        released++;
                    } catch (Throwable ignored) {
                    }
                }
            }
            VH_BY_MIP_LEVEL.set(contents, new NativeImage[] { levels[0] });
        }
        return released;
    }
}
