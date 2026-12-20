package com.xgdt.dx12.mixin;

import java.util.Map;
import java.util.Queue;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleGroup;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.TrackingEmitter;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 14B: protects 1% / 0.1% frame-time lows during particle bursts (explosions,
 * fireworks, rain, farms) without altering close-range or crisp particle visuals:
 * <ul>
 *   <li>When active particles exceed 2048, skips spawning new particles beyond 48 blocks
 *       (before {@code ParticleProvider.createParticle} allocates the object).</li>
 *   <li>When active particles exceed 6000, skips spawning new particles beyond 32 blocks.</li>
 *   <li>Skips {@code ParticleEngine.tick()} work when all particle containers are empty.</li>
 * </ul>
 */
@Mixin(ParticleEngine.class)
public class ParticlePerfMixin {

    @Unique
    private static final int DX12_SOFT_CAP = 2048;
    @Unique
    private static final int DX12_HARD_CAP = 6000;
    @Unique
    private static final double DX12_SOFT_DIST_SQ = 48.0 * 48.0;
    @Unique
    private static final double DX12_HARD_DIST_SQ = 32.0 * 32.0;

    @Shadow
    @Final
    private Map<ParticleRenderType, ParticleGroup<?>> particles;

    @Shadow
    @Final
    private Queue<TrackingEmitter> trackingEmitters;

    @Shadow
    @Final
    private Queue<Particle> particlesToAdd;

    @Unique
    private ParticleGroup<?>[] dx12$groupCache;
    @Unique
    private int dx12$groupCacheSize = -1;

    @Inject(method = "tick", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$skipEmptyTick(CallbackInfo ci) {
        if (this.particles.isEmpty()) {
            this.dx12$groupCacheSize = -1;
            if (this.trackingEmitters.isEmpty() && this.particlesToAdd.isEmpty()) {
                ci.cancel();
            }
        }
    }

    @Inject(method = "createParticle", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$capDistantParticles(
        ParticleOptions options,
        double x,
        double y,
        double z,
        double xd,
        double yd,
        double zd,
        CallbackInfoReturnable<Particle> cir
    ) {
        int groupCount = this.particles.size();
        if (groupCount == 0) {
            this.dx12$groupCacheSize = -1;
            return;
        }
        ParticleGroup<?>[] groups = this.dx12$groupCache;
        if (groups == null || this.dx12$groupCacheSize != groupCount) {
            groups = this.particles.values().toArray(
                groups != null && groups.length >= groupCount ? groups : new ParticleGroup<?>[groupCount]);
            this.dx12$groupCache = groups;
            this.dx12$groupCacheSize = groupCount;
        }
        int total = 0;
        boolean distChecked = false;
        double distSq = 0.0;
        for (int i = 0; i < groupCount; i++) {
            total += groups[i].size();
            if (total <= DX12_SOFT_CAP) {
                continue;
            }
            if (!distChecked) {
                Minecraft mc = Minecraft.getInstance();
                if (mc == null || mc.gameRenderer == null) {
                    return;
                }
                Camera camera = mc.gameRenderer.mainCamera();
                if (camera == null || !camera.isInitialized()) {
                    return;
                }
                Vec3 camPos = camera.position();
                double dx = x - camPos.x;
                double dy = y - camPos.y;
                double dz = z - camPos.z;
                distSq = dx * dx + dy * dy + dz * dz;
                if (distSq <= DX12_HARD_DIST_SQ) {
                    return;
                }
                if (distSq > DX12_SOFT_DIST_SQ) {
                    cir.setReturnValue(null);
                    return;
                }
                distChecked = true;
            }
            if (total > DX12_HARD_CAP) {
                cir.setReturnValue(null);
                return;
            }
        }
    }
}
