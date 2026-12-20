package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.texture.SpriteMipRelease;
import java.util.List;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Releases CPU-side mip levels {@code [1..n-1]} on non-animated sprites after
 * {@link TextureAtlas#upload(SpriteLoader.Preparations)} completes.
 */
@Mixin(TextureAtlas.class)
public abstract class SpriteMipReleaseMixin {

    @Shadow
    private List<TextureAtlasSprite> sprites;

    @Inject(method = "upload", at = @At("RETURN"), remap = false)
    private void dx12$releaseSpriteMipLevels(SpriteLoader.Preparations preparations, CallbackInfo ci) {
        if (preparations == null || preparations.mipLevel() == 0) {
            return;
        }
        if (!Dx12Config.getInstance().isSpriteMipRelease()) {
            return;
        }
        SpriteMipRelease.releaseNonAnimatedMipLevels(this.sprites);
    }
}
