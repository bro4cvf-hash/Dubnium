package com.xgdt.dx12.mixin;

import com.xgdt.dx12.compat.ModCompatFlags;
import com.xgdt.dx12.compat.SupersededModsGuard;
import com.xgdt.dx12.config.Dx12Config;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Neutralizes MoreCulling ({@code moreculling}) when installed alongside DirectXmod, since
 * DirectXmod provides native GPU-driven + CPU culling that supersedes it.
 *
 * <p>Uses {@link Pseudo} and {@code require = 0} so there is zero runtime cost or failure when
 * MoreCulling is absent or uses a different versioned signature.
 */
@Pseudo
@Mixin(targets = "ca.fxco.moreculling.MoreCullingClient", remap = false)
public abstract class MoreCullingDisableMixin {

    @Inject(method = "onInitializeClient", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void dx12$disableMoreCullingInit(CallbackInfo ci) {
        if (!ModCompatFlags.isMoreCullingLoaded() || !Dx12Config.getInstance().isDisableSupersededMods()) {
            return;
        }
        SupersededModsGuard.disableMoreCullingConfig();
        ci.cancel();
    }
}
