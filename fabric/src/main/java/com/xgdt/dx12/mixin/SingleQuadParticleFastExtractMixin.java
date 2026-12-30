package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.cull.OcclusionCuller;
import com.xgdt.dx12.particle.GpuParticleConfig;
import com.xgdt.dx12.particle.GpuParticleManager;
import com.xgdt.dx12.particle.ParticleExtractGuard;
import com.xgdt.dx12.texture.mixinhelp.AtlasAnimVisibility;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Direct fast-extract path for standard {@link SingleQuadParticle} subclasses.
 *
 * <p>Bypasses per-particle {@code new Quaternionf()} allocation and the virtual
 * {@code QuadParticleRenderState#add} dispatch by culling inline via {@link OcclusionCuller}
 * and writing directly into {@link GpuParticleManager#captureFast}.
 *
 * <p>Subclasses that override {@code extract} or either {@code extractRotatedQuad} overload
 * are excluded via {@link ParticleExtractGuard} and fall through untouched to vanilla.
 */
@Mixin(SingleQuadParticle.class)
public abstract class SingleQuadParticleFastExtractMixin extends Particle {

    @Unique
    private static final ThreadLocal<Quaternionf> DX12_SCRATCH_QUAT =
        ThreadLocal.withInitial(Quaternionf::new);

    @Unique
    private static final ThreadLocal<float[]> DX12_CORNER_CACHE =
        ThreadLocal.withInitial(() -> new float[12]);

    @Unique
    private static final ThreadLocal<int[]> DX12_QUAT_BITS_CACHE =
        ThreadLocal.withInitial(() -> new int[5]);

    @Shadow
    protected float rCol;

    @Shadow
    protected float gCol;

    @Shadow
    protected float bCol;

    @Shadow
    protected float alpha;

    @Shadow
    protected float roll;

    @Shadow
    protected float oRoll;

    @Shadow
    public abstract SingleQuadParticle.FacingCameraMode getFacingCameraMode();

    @Shadow
    protected abstract SingleQuadParticle.Layer getLayer();

    @Shadow
    public abstract float getQuadSize(float partialTick);

    @Shadow
    protected abstract float getU0();

    @Shadow
    protected abstract float getU1();

    @Shadow
    protected abstract float getV0();

    @Shadow
    protected abstract float getV1();

    protected SingleQuadParticleFastExtractMixin(ClientLevel level, double x, double y, double z) {
        super(level, x, y, z);
    }

    @Inject(method = "extract", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$fastExtract(
            QuadParticleRenderState renderState,
            Camera camera,
            float partialTick,
            CallbackInfo ci) {
        if (!Dx12Config.getInstance().isFastParticleExtract()) {
            return;
        }
        if (!ParticleExtractGuard.isSafe(this.getClass())) {
            return;
        }

        Vec3 camPos = camera.position();
        float px = (float) (Mth.lerp((double) partialTick, this.xo, this.x) - camPos.x());
        float py = (float) (Mth.lerp((double) partialTick, this.yo, this.y) - camPos.y());
        float pz = (float) (Mth.lerp((double) partialTick, this.zo, this.z) - camPos.z());

        if (OcclusionCuller.isParticleCulled(px, py, pz)) {
            ci.cancel();
            return;
        }
        AtlasAnimVisibility.markBlockUvDynamic(this.getU0(), this.getV0(), this.getU1(), this.getV1());
        if (!GpuParticleConfig.shouldUseGpuParticles()) {
            return;
        }
        // Match QuadParticleRenderStateGpuMixin: avoid capturing into GpuParticleManager while
        // executeTranslucentAfterTerrain skips flush inside an active MC 26.3 RenderPass.
        if (Boolean.TRUE) {
            return;
        }

        Quaternionf q = DX12_SCRATCH_QUAT.get();
        q.identity();
        this.getFacingCameraMode().setRotation(q, camera, partialTick);
        if (this.roll != 0.0f) {
            q.rotateZ(Mth.lerp(partialTick, this.oRoll, this.roll));
        }

        if (Dx12Config.getInstance().isParticleCornerCache()) {
            dx12$updateCornerCache(q.x, q.y, q.z, q.w, DX12_QUAT_BITS_CACHE.get(), DX12_CORNER_CACHE.get());
        }

        boolean captured = GpuParticleManager.getInstance().captureFast(
            this.getLayer(),
            px, py, pz,
            q.x, q.y, q.z, q.w,
            this.getQuadSize(partialTick),
            this.getU0(), this.getU1(), this.getV0(), this.getV1(),
            ARGB.colorFromFloat(this.alpha, this.rCol, this.gCol, this.bCol),
            this.getLightCoords(partialTick)
        );
        if (captured) {
            ci.cancel();
        }
    }

    /**
     * Polydium-style 4-corner quaternion cache: compares raw IEEE-754 float bits of
     * {@code (qx, qy, qz, qw)} against the last cached quaternion and reuses the pre-rotated
     * unit quad corners {@code (±1, ±1, 0)} on a bit-exact hit (zero allocation).
     *
     * @return {@code true} on cache hit, {@code false} when corners were recomputed.
     */
    @Unique
    private static boolean dx12$updateCornerCache(
            float qx, float qy, float qz, float qw,
            int[] quatBits, float[] corners) {
        int bx = Float.floatToRawIntBits(qx);
        int by = Float.floatToRawIntBits(qy);
        int bz = Float.floatToRawIntBits(qz);
        int bw = Float.floatToRawIntBits(qw);
        if (quatBits[4] != 0
                && quatBits[0] == bx
                && quatBits[1] == by
                && quatBits[2] == bz
                && quatBits[3] == bw) {
            return true;
        }
        float qx2 = qx + qx;
        float qy2 = qy + qy;
        float qz2 = qz + qz;
        float qxx = qx * qx2;
        float qyy = qy * qy2;
        float qzz = qz * qz2;
        float qxy = qx * qy2;
        float qxz = qx * qz2;
        float qyz = qy * qz2;
        float qwx = qw * qx2;
        float qwy = qw * qy2;
        float qwz = qw * qz2;

        float rx = 1.0f - (qyy + qzz);
        float ry = qxy + qwz;
        float rz = qxz - qwy;

        float ux = qxy - qwz;
        float uy = 1.0f - (qxx + qzz);
        float uz = qyz + qwx;

        // (-1, -1, 0)
        corners[0] = -rx - ux;
        corners[1] = -ry - uy;
        corners[2] = -rz - uz;
        // (-1, +1, 0)
        corners[3] = -rx + ux;
        corners[4] = -ry + uy;
        corners[5] = -rz + uz;
        // (+1, +1, 0)
        corners[6] = rx + ux;
        corners[7] = ry + uy;
        corners[8] = rz + uz;
        // (+1, -1, 0)
        corners[9] = rx - ux;
        corners[10] = ry - uy;
        corners[11] = rz - uz;

        quatBits[0] = bx;
        quatBits[1] = by;
        quatBits[2] = bz;
        quatBits[3] = bw;
        quatBits[4] = 1;
        return false;
    }
}
