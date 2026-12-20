package com.xgdt.dx12.mixin;

import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Wave 8B (BadOptimizations-style): Skips regenerating the 16x16 lightmap texture when all
 * {@link LightmapRenderState} inputs are bit-for-bit identical to the previous rendered state.
 *
 * <p>Verified via MC 26.2 bytecode: {@code Lightmap.render(LightmapRenderState)} reads 6 floats
 * ({@code skyFactor}, {@code blockFactor}, {@code nightVisionEffectIntensity},
 * {@code darknessEffectScale}, {@code bossOverlayWorldDarkening}, {@code brightness}) and
 * 4 {@link Vector3fc} values ({@code blockLightTint}, {@code skyLightColor}, {@code ambientColor},
 * {@code nightVisionColor}) into the Std140 UBO, renders a fullscreen triangle, and rotates the
 * ring buffer. Skipping on exact raw-bit equality is 100% pixel-identical and zero-allocation.
 */
@Mixin(value = Lightmap.class, remap = false)
public abstract class LightmapSkipMixin {
    @Unique
    private boolean dx12_hasSnapshot;

    @Unique
    private int dx12_skyFactorBits;
    @Unique
    private int dx12_blockFactorBits;
    @Unique
    private int dx12_nightVisionIntensityBits;
    @Unique
    private int dx12_darknessScaleBits;
    @Unique
    private int dx12_bossDarkeningBits;
    @Unique
    private int dx12_brightnessBits;

    @Unique
    private int dx12_blockTintXBits;
    @Unique
    private int dx12_blockTintYBits;
    @Unique
    private int dx12_blockTintZBits;

    @Unique
    private int dx12_skyColorXBits;
    @Unique
    private int dx12_skyColorYBits;
    @Unique
    private int dx12_skyColorZBits;

    @Unique
    private int dx12_ambientXBits;
    @Unique
    private int dx12_ambientYBits;
    @Unique
    private int dx12_ambientZBits;

    @Unique
    private int dx12_nightColorXBits;
    @Unique
    private int dx12_nightColorYBits;
    @Unique
    private int dx12_nightColorZBits;

    @Inject(method = "render", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_skipUnchangedLightmap(LightmapRenderState state, CallbackInfo ci) {
        if (state == null || !state.needsUpdate) {
            return;
        }
        Vector3fc blockTint = state.blockLightTint;
        Vector3fc skyColor = state.skyLightColor;
        Vector3fc ambient = state.ambientColor;
        Vector3fc nightColor = state.nightVisionColor;
        if (blockTint == null || skyColor == null || ambient == null || nightColor == null) {
            this.dx12_hasSnapshot = false;
            return;
        }

        int skyFactorBits = Float.floatToRawIntBits(state.skyFactor);
        int blockFactorBits = Float.floatToRawIntBits(state.blockFactor);
        int nightVisionIntensityBits = Float.floatToRawIntBits(state.nightVisionEffectIntensity);
        int darknessScaleBits = Float.floatToRawIntBits(state.darknessEffectScale);
        int bossDarkeningBits = Float.floatToRawIntBits(state.bossOverlayWorldDarkening);
        int brightnessBits = Float.floatToRawIntBits(state.brightness);

        int btX = Float.floatToRawIntBits(blockTint.x());
        int btY = Float.floatToRawIntBits(blockTint.y());
        int btZ = Float.floatToRawIntBits(blockTint.z());

        int scX = Float.floatToRawIntBits(skyColor.x());
        int scY = Float.floatToRawIntBits(skyColor.y());
        int scZ = Float.floatToRawIntBits(skyColor.z());

        int amX = Float.floatToRawIntBits(ambient.x());
        int amY = Float.floatToRawIntBits(ambient.y());
        int amZ = Float.floatToRawIntBits(ambient.z());

        int ncX = Float.floatToRawIntBits(nightColor.x());
        int ncY = Float.floatToRawIntBits(nightColor.y());
        int ncZ = Float.floatToRawIntBits(nightColor.z());

        if (this.dx12_hasSnapshot
                && this.dx12_skyFactorBits == skyFactorBits
                && this.dx12_blockFactorBits == blockFactorBits
                && this.dx12_nightVisionIntensityBits == nightVisionIntensityBits
                && this.dx12_darknessScaleBits == darknessScaleBits
                && this.dx12_bossDarkeningBits == bossDarkeningBits
                && this.dx12_brightnessBits == brightnessBits
                && this.dx12_blockTintXBits == btX
                && this.dx12_blockTintYBits == btY
                && this.dx12_blockTintZBits == btZ
                && this.dx12_skyColorXBits == scX
                && this.dx12_skyColorYBits == scY
                && this.dx12_skyColorZBits == scZ
                && this.dx12_ambientXBits == amX
                && this.dx12_ambientYBits == amY
                && this.dx12_ambientZBits == amZ
                && this.dx12_nightColorXBits == ncX
                && this.dx12_nightColorYBits == ncY
                && this.dx12_nightColorZBits == ncZ) {
            ci.cancel();
            return;
        }

        this.dx12_skyFactorBits = skyFactorBits;
        this.dx12_blockFactorBits = blockFactorBits;
        this.dx12_nightVisionIntensityBits = nightVisionIntensityBits;
        this.dx12_darknessScaleBits = darknessScaleBits;
        this.dx12_bossDarkeningBits = bossDarkeningBits;
        this.dx12_brightnessBits = brightnessBits;

        this.dx12_blockTintXBits = btX;
        this.dx12_blockTintYBits = btY;
        this.dx12_blockTintZBits = btZ;

        this.dx12_skyColorXBits = scX;
        this.dx12_skyColorYBits = scY;
        this.dx12_skyColorZBits = scZ;

        this.dx12_ambientXBits = amX;
        this.dx12_ambientYBits = amY;
        this.dx12_ambientZBits = amZ;

        this.dx12_nightColorXBits = ncX;
        this.dx12_nightColorYBits = ncY;
        this.dx12_nightColorZBits = ncZ;

        this.dx12_hasSnapshot = true;
    }
}
