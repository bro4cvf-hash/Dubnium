package com.xgdt.dx12.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.gui.ExtraTogglesPolicy;
import com.xgdt.dx12.terrain.GpuTerrainFogState;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.MoonPhase;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 7B: User-configurable fog, sky element, and weather toggles.
 *
 * <p>All toggles default to vanilla-faithful values in {@link Dx12Config}; zero visual
 * change unless the user explicitly disables an option.
 *
 * <p>Nested mixin classes (all must be registered in {@code gl4dx12.mixins.json}):
 * <ul>
 *   <li>{@code ExtraFogSkyTogglesMixin$FogRendererMixin}</li>
 *   <li>{@code ExtraFogSkyTogglesMixin$SkyRendererMixin}</li>
 *   <li>{@code ExtraFogSkyTogglesMixin$WeatherEffectRendererMixin}</li>
 * </ul>
 */
public final class ExtraFogSkyTogglesMixin {

    public static final float DISABLED_FOG_DISTANCE = 100_000.0f;

    public static final int DIM_OVERWORLD = 0;
    public static final int DIM_NETHER = 1;
    public static final int DIM_END = 2;
    public static final int DIM_OTHER = 3;

    public static final int FLUID_NONE = 0;
    public static final int FLUID_WATER = 1;
    public static final int FLUID_LAVA = 2;
    public static final int FLUID_POWDER_SNOW = 3;

    private ExtraFogSkyTogglesMixin() {
    }

    /**
     * Evaluates the fog toggle hierarchy:
     * <ol>
     *   <li>If {@code fogMaster} is {@code false}, fog is always disabled.</li>
     *   <li>Submersion fluids (water, lava, powder snow) take precedence over dimension toggles.</li>
     *   <li>Otherwise, the active dimension toggle (overworld, nether, end) decides.</li>
     * </ol>
     */
    public static boolean shouldDisableFog(
        boolean fogMaster,
        boolean fogOverworld,
        boolean fogNether,
        boolean fogEnd,
        boolean fogWater,
        boolean fogLava,
        boolean fogPowderSnow,
        int dimensionKind,
        int fluidKind
    ) {
        if (!fogMaster) {
            return true;
        }
        switch (fluidKind) {
            case FLUID_WATER:
                return !fogWater;
            case FLUID_LAVA:
                return !fogLava;
            case FLUID_POWDER_SNOW:
                return !fogPowderSnow;
            default:
                break;
        }
        switch (dimensionKind) {
            case DIM_OVERWORLD:
                return !fogOverworld;
            case DIM_NETHER:
                return !fogNether;
            case DIM_END:
                return !fogEnd;
            default:
                return false;
        }
    }

    /**
     * Runs at higher priority ({@code 1500}) than {@link FogRendererLodMixin} (default {@code 1000})
     * so user fog-disable toggles cleanly win when active without conflicting injection points.
     */
    @Mixin(value = FogRenderer.class, priority = 1500)
    public static class FogRendererMixin {

        @Inject(
            method = "setupFog(Lnet/minecraft/client/Camera;ILnet/minecraft/client/DeltaTracker;FLnet/minecraft/client/multiplayer/ClientLevel;)Lnet/minecraft/client/renderer/fog/FogData;",
            at = @At("RETURN"),
            remap = false
        )
        private void dx12$applyFogToggles(
            Camera camera,
            int renderDistance,
            DeltaTracker delta,
            float partialTick,
            ClientLevel level,
            CallbackInfoReturnable<FogData> cir
        ) {
            FogData fog = cir.getReturnValue();
            if (fog == null) {
                GpuTerrainFogState.reset();
                return;
            }
            Dx12Config cfg = Dx12Config.getInstance();
            int dimKind = ExtraTogglesPolicy.DIM_OTHER;
            if (level != null) {
                ResourceKey<Level> dim = level.dimension();
                if (Level.OVERWORLD.equals(dim)) {
                    dimKind = ExtraTogglesPolicy.DIM_OVERWORLD;
                } else if (Level.NETHER.equals(dim)) {
                    dimKind = ExtraTogglesPolicy.DIM_NETHER;
                } else if (Level.END.equals(dim)) {
                    dimKind = ExtraTogglesPolicy.DIM_END;
                }
            }
            int fluidKind = ExtraTogglesPolicy.FLUID_NONE;
            if (camera != null) {
                FogType fluid = camera.getFluidInCamera();
                if (fluid == FogType.WATER) {
                    fluidKind = ExtraTogglesPolicy.FLUID_WATER;
                } else if (fluid == FogType.LAVA) {
                    fluidKind = ExtraTogglesPolicy.FLUID_LAVA;
                } else if (fluid == FogType.POWDER_SNOW) {
                    fluidKind = ExtraTogglesPolicy.FLUID_POWDER_SNOW;
                }
            }
            if (ExtraTogglesPolicy.shouldDisableFog(
                cfg.isFogMaster(),
                cfg.isFogOverworld(),
                cfg.isFogNether(),
                cfg.isFogEnd(),
                cfg.isFogWater(),
                cfg.isFogLava(),
                cfg.isFogPowderSnow(),
                dimKind,
                fluidKind
            )) {
                fog.environmentalStart = ExtraTogglesPolicy.DISABLED_FOG_DISTANCE;
                fog.environmentalEnd = ExtraTogglesPolicy.DISABLED_FOG_DISTANCE;
                fog.renderDistanceStart = ExtraTogglesPolicy.DISABLED_FOG_DISTANCE;
                fog.renderDistanceEnd = ExtraTogglesPolicy.DISABLED_FOG_DISTANCE;
                fog.skyEnd = ExtraTogglesPolicy.DISABLED_FOG_DISTANCE;
                fog.cloudEnd = ExtraTogglesPolicy.DISABLED_FOG_DISTANCE;
            }
            GpuTerrainFogState.updateFromFogData(fog.renderDistanceEnd);
        }
    }

    @Mixin(SkyRenderer.class)
    public static class SkyRendererMixin {

        @Inject(
            method = "renderSun(Lcom/mojang/renderpearl/api/commands/RenderPass;FLcom/mojang/blaze3d/vertex/PoseStack;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleSun(RenderPass pass, float alpha, PoseStack poseStack, CallbackInfo ci) {
            if (!Dx12Config.getInstance().isSkySun()) {
                ci.cancel();
            }
        }

        @Inject(
            method = "renderMoon(Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/world/level/MoonPhase;FLcom/mojang/blaze3d/vertex/PoseStack;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleMoon(RenderPass pass, MoonPhase phase, float alpha, PoseStack poseStack, CallbackInfo ci) {
            if (!Dx12Config.getInstance().isSkyMoon()) {
                ci.cancel();
            }
        }

        @Inject(
            method = "renderStars(Lcom/mojang/renderpearl/api/commands/RenderPass;FLcom/mojang/blaze3d/vertex/PoseStack;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleStars(RenderPass pass, float alpha, PoseStack poseStack, CallbackInfo ci) {
            if (!Dx12Config.getInstance().isSkyStars()) {
                ci.cancel();
            }
        }

        @Inject(
            method = "renderSkyDisc(Lcom/mojang/renderpearl/api/commands/RenderPass;Lorg/joml/Vector3fc;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleSkyDisc(RenderPass pass, Vector3fc skyColor, CallbackInfo ci) {
            if (!Dx12Config.getInstance().isSkyGradient()) {
                ci.cancel();
            }
        }

        @Inject(
            method = "renderDarkDisc(Lcom/mojang/renderpearl/api/commands/RenderPass;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleDarkDisc(RenderPass pass, CallbackInfo ci) {
            if (!Dx12Config.getInstance().isSkyGradient()) {
                ci.cancel();
            }
        }

        @Inject(
            method = "renderSunriseAndSunset(Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/blaze3d/vertex/PoseStack;FLorg/joml/Vector4fc;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleSunriseSunset(RenderPass pass, PoseStack poseStack, float sunAngle, Vector4fc sunriseColor, CallbackInfo ci) {
            if (!Dx12Config.getInstance().isSkyGradient()) {
                ci.cancel();
            }
        }
    }

    /**
     * Skips weather column extraction in {@link WeatherEffectRenderer#extractRenderState}
     * (and resets {@link WeatherRenderState}) when rain/snow rendering is disabled.
     * Does not touch {@link WeatherEffectRendererGpuMixin}'s {@code render} hook.
     */
    @Mixin(WeatherEffectRenderer.class)
    public static class WeatherEffectRendererMixin {

        @Inject(
            method = "extractRenderState(Lnet/minecraft/client/multiplayer/ClientLevel;FLnet/minecraft/world/phys/Vec3;Lnet/minecraft/client/renderer/state/level/WeatherRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
        )
        private void dx12$toggleRainSnow(
            ClientLevel level,
            float partialTick,
            Vec3 cameraPos,
            WeatherRenderState renderState,
            CallbackInfo ci
        ) {
            if (!Dx12Config.getInstance().isRenderRainSnow()) {
                if (renderState != null) {
                    renderState.reset();
                }
                ci.cancel();
            }
        }
    }
}
