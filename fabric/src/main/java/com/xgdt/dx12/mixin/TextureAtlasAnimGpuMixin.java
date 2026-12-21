package com.xgdt.dx12.mixin;

import com.xgdt.dx12.dx12.Dx12GpuAnimTexNative;
import com.xgdt.dx12.dx12.ReloadInvalidationHook;
import com.xgdt.dx12.texture.AnimationToggleRegistry;
import com.xgdt.dx12.texture.mixinhelp.AtlasAnimCache;
import com.xgdt.dx12.texture.mixinhelp.AtlasAnimDispatcher;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces vanilla {@link TextureAtlas#uploadAnimationFrames()} per-sprite render-pass draws
 * with batched D3D12 compute dispatches via {@link Dx12GpuAnimTexNative}.
 */
@Mixin(TextureAtlas.class)
public abstract class TextureAtlasAnimGpuMixin {

    /** Wave 7 stub hook: AnimationToggleRegistry may assign a sprite filter predicate here. */
    @Unique
    private static volatile Predicate<Identifier> dx12$animFilter = AnimationToggleRegistry::shouldTickSprite;

    @Shadow
    private List<TextureAtlasSprite> sprites;

    @Shadow
    private List<SpriteContents.AnimationState> animatedTexturesStates;

    @Shadow
    private int mipLevelCount;

    @Unique
    private AtlasAnimCache dx12$animCache;

    @Unique
    private AtlasAnimCache dx12$getAnimCache() {
        AtlasAnimCache cache = this.dx12$animCache;
        if (cache == null) {
            cache = new AtlasAnimCache();
            this.dx12$animCache = cache;
        }
        return cache;
    }

    @Inject(method = "uploadAnimationFrames", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$uploadAnimationFramesGpu(CallbackInfo ci) {
        if (AtlasAnimDispatcher.uploadAnimationFrames(
                (AbstractTexture) (Object) this,
                this.dx12$getAnimCache(),
                this.sprites,
                this.animatedTexturesStates,
                this.mipLevelCount,
                dx12$animFilter)) {
            ci.cancel();
        }
    }

    @Inject(method = "clearTextureData", at = @At("HEAD"), remap = false)
    private void dx12$clearAnimCacheOnClear(CallbackInfo ci) {
        this.dx12$getAnimCache().invalidateCache();
        ReloadInvalidationHook.notifyFontReload();
    }

    @Inject(method = "releaseTextures", at = @At("HEAD"), remap = false)
    private void dx12$clearAnimCacheOnRelease(CallbackInfo ci) {
        this.dx12$getAnimCache().invalidateCache();
        ReloadInvalidationHook.notifyFontReload();
    }
}
