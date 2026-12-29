package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.gui.ExtraTogglesPolicy;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 7B: Flat biome color fallback, instant sneak camera eye-height snap,
 * and post-effect shader prevention toggles.
 *
 * <p>All toggles default to vanilla-faithful values in {@link Dx12Config}; zero visual
 * change unless the user explicitly enables/disables an option.
 *
 * <p>Nested mixin classes (all must be registered in {@code gl4dx12.mixins.json}):
 * <ul>
 *   <li>{@code ExtraBiomeAndQolMixin$BiomeColorsMixin}</li>
 *   <li>{@code ExtraBiomeAndQolMixin$CameraInstantSneakMixin}</li>
 *   <li>{@code ExtraBiomeAndQolMixin$GameRendererPostShaderMixin}</li>
 * </ul>
 */
public final class ExtraBiomeAndQolMixin {

    public static final int FLAT_GRASS_COLOR = 0x7FB238;
    public static final int FLAT_FOLIAGE_COLOR = 0x59AE30;
    public static final int FLAT_WATER_COLOR = 0x3F76E4;

    private ExtraBiomeAndQolMixin() {
    }

    @Mixin(BiomeColors.class)
    public static class BiomeColorsMixin {

        @Inject(
            method = "getAverageGrassColor(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)I",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private static void dx12$flatGrassColor(
            BlockAndTintGetter level,
            BlockPos pos,
            CallbackInfoReturnable<Integer> cir
        ) {
            if (!Dx12Config.getInstance().isBiomeColors()) {
                cir.setReturnValue(ExtraTogglesPolicy.FLAT_GRASS_COLOR);
            }
        }

        @Inject(
            method = "getAverageFoliageColor(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)I",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private static void dx12$flatFoliageColor(
            BlockAndTintGetter level,
            BlockPos pos,
            CallbackInfoReturnable<Integer> cir
        ) {
            if (!Dx12Config.getInstance().isBiomeColors()) {
                cir.setReturnValue(ExtraTogglesPolicy.FLAT_FOLIAGE_COLOR);
            }
        }

        @Inject(
            method = "getAverageWaterColor(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)I",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private static void dx12$flatWaterColor(
            BlockAndTintGetter level,
            BlockPos pos,
            CallbackInfoReturnable<Integer> cir
        ) {
            if (!Dx12Config.getInstance().isBiomeColors()) {
                cir.setReturnValue(ExtraTogglesPolicy.FLAT_WATER_COLOR);
            }
        }
    }

    @Mixin(Camera.class)
    public static class CameraInstantSneakMixin {

        @Shadow
        private Entity entity;

        @Shadow
        private float eyeHeight;

        @Shadow
        private float eyeHeightOld;

        @Inject(method = "tick()V", at = @At("RETURN"), remap = false)
        private void dx12$instantSneakEyeHeight(CallbackInfo ci) {
            if (Dx12Config.getInstance().isInstantSneak() && this.entity != null) {
                float target = this.entity.getEyeHeight();
                this.eyeHeight = target;
                this.eyeHeightOld = target;
            }
        }
    }

    @Mixin(GameRenderer.class)
    public static class GameRendererPostShaderMixin {

        @Inject(method = "toggleSpectatorPostEffect()V", at = @At("HEAD"), cancellable = true, remap = false)
        private void dx12$preventTogglePostEffect(CallbackInfo ci) {
            if (Dx12Config.getInstance().isPreventPostShaders()) {
                ci.cancel();
            }
        }

        @Inject(
            method = "checkEntityPostEffect(Lnet/minecraft/world/entity/Entity;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$preventEntityPostEffect(Entity entity, CallbackInfo ci) {
            if (Dx12Config.getInstance().isPreventPostShaders()) {
                ci.cancel();
            }
        }

        @Inject(
            method = "setSpectatedEntityPostEffect(Lnet/minecraft/resources/Identifier;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$preventSetPostEffect(Identifier postEffectId, CallbackInfo ci) {
            if (Dx12Config.getInstance().isPreventPostShaders()) {
                ci.cancel();
            }
        }
    }
}
