package com.xgdt.dx12.mixin;

import com.xgdt.dx12.texture.AnimationToggleRegistry;
import com.xgdt.dx12.texture.AnimationToggleRegistry.AnimCategory;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import net.minecraft.client.renderer.texture.SpriteContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 7A: live reload-free gating for block atlas sprite animations.
 * Cancels {@link SpriteContents.AnimationState#tick()} before advancing frame state
 * or marking the sprite dirty, using a cached {@link AnimCategory} resolved once.
 */
@Mixin(SpriteContents.AnimationState.class)
public abstract class AnimationToggleMixin {

    @Unique
    private static final VarHandle DX12_VH_ANIM_INFO;

    @Unique
    private static final VarHandle DX12_VH_ANIM_OUTER;

    static {
        VarHandle vhInfo = null;
        VarHandle vhOuter = null;
        try {
            MethodHandles.Lookup base = MethodHandles.lookup();
            Class<?> stateCls = SpriteContents.AnimationState.class;
            Class<?> animCls = Class.forName(
                "net.minecraft.client.renderer.texture.SpriteContents$AnimatedTexture"
            );
            vhInfo = MethodHandles.privateLookupIn(stateCls, base)
                .findVarHandle(stateCls, "animationInfo", animCls);
            vhOuter = MethodHandles.privateLookupIn(animCls, base)
                .findVarHandle(animCls, "this$0", SpriteContents.class);
        } catch (Throwable ignored) {
        }
        DX12_VH_ANIM_INFO = vhInfo;
        DX12_VH_ANIM_OUTER = vhOuter;
    }

    @Shadow
    private boolean isDirty;

    @Unique
    private AnimCategory dx12$animCategory;

    @Unique
    private boolean dx12$categoryResolved;

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$gateAnimationTick(CallbackInfo ci) {
        AnimCategory category = this.dx12$animCategory;
        if (!this.dx12$categoryResolved) {
            category = this.dx12$resolveCategory();
            this.dx12$animCategory = category;
            this.dx12$categoryResolved = true;
        }
        if (category != null && !AnimationToggleRegistry.isCategoryAllowed(category)) {
            this.isDirty = false;
            ci.cancel();
        }
    }

    @Unique
    private AnimCategory dx12$resolveCategory() {
        if (DX12_VH_ANIM_INFO == null || DX12_VH_ANIM_OUTER == null) {
            return null;
        }
        try {
            Object animInfo = DX12_VH_ANIM_INFO.get(this);
            if (animInfo == null) {
                return null;
            }
            SpriteContents contents = (SpriteContents) DX12_VH_ANIM_OUTER.get(animInfo);
            if (contents == null || contents.name() == null) {
                return null;
            }
            return AnimationToggleRegistry.classify(contents.name().getPath());
        } catch (Throwable ignored) {
            return null;
        }
    }
}
