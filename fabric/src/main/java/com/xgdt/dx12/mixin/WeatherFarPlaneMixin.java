package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Caps the far-plane distance passed in the weather/world-border pass (VulkanMod port).
 *
 * <p>In MC 26.3, {@code LevelRenderer#prepareTranslucents()} reads
 * {@link CameraRenderState#depthFar} directly when preparing the world border
 * (previously inside {@code lambda$addWeatherPass$0} in MC 26.2) instead of calling
 * {@code GameRenderer#getDepthFar()}.
 * When {@link Dx12Config#isWeatherFarPlaneCap()} is enabled and LOD rendering is inactive,
 * this caps that value to {@code renderDistance * 16 * 4.0F} (matching vanilla's render-distance
 * depth-far baseline so high-altitude or cloud-range extensions don't over-extend the pass).
 */
@Mixin(LevelRenderer.class)
public class WeatherFarPlaneMixin {

    @Shadow
    @Final
    private OptionsRenderState optionsRenderState;

    @Redirect(
        method = "prepareTranslucents",
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/client/renderer/state/level/CameraRenderState;depthFar:F",
            opcode = Opcodes.GETFIELD
        ),
        remap = false
    )
    private float dx12$capWeatherFarPlane(CameraRenderState cameraState) {
        float depthFar = cameraState.depthFar;
        Dx12Config config = Dx12Config.getInstance();
        if (!config.isWeatherFarPlaneCap() || config.isLodActive()) {
            return depthFar;
        }
        // optionsRenderState.renderDistance is in chunks; 16 blocks/chunk * 4.0F = 64.0F.
        float cap = this.optionsRenderState.renderDistance * 64.0F;
        return Math.min(depthFar, cap);
    }
}
