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
    @Unique
    private int dx12$rngState = 0x6D2B79F5;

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
        for (int i = 0; i < groupCount; i++) {
            total += groups[i].size();
        }
        // Fast accept when comfortably below the soft-cap reservoir band (cap - cap / 4).
        if (total <= DX12_SOFT_CAP - (DX12_SOFT_CAP >>> 2)) {
            return;
        }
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
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq <= DX12_HARD_DIST_SQ) {
            return;
        }
        int cap = (distSq > DX12_SOFT_DIST_SQ) ? DX12_SOFT_CAP : DX12_HARD_CAP;
        int rng = dx12$nextXorShift32(this.dx12$rngState);
        this.dx12$rngState = rng;
        if (!dx12$acceptReservoir(total, cap, rng)) {
            cir.setReturnValue(null);
        }
    }

    @Unique
    private static int dx12$nextXorShift32(int state) {
        int x = state != 0 ? state : 0x9E3779B9;
        x ^= x << 13;
        x ^= x >>> 17;
        x ^= x << 5;
        return x;
    }

    /**
     * Polydium {@code ParticleReservoir}-style probabilistic acceptance:
     * accept always when {@code free >= cap / 4}, reject when {@code free <= 0},
     * else accept with probability {@code (free / band)^2} where {@code band = cap / 4}.
     */
    @Unique
    private static boolean dx12$acceptReservoir(int active, int cap, int rngState) {
        if (cap <= 0) {
            return false;
        }
        int free = cap - active;
        if (free <= 0) {
            return false;
        }
        int band = cap >>> 2;
        if (band <= 0 || free >= band) {
            return true;
        }
        float u = (rngState >>> 8) * (1.0f / (1 << 24));
        float ratio = (float) free / (float) band;
        return u < ratio * ratio;
    }
}
