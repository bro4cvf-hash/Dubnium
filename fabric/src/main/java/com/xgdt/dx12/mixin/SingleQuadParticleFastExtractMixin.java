package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.cull.OcclusionCuller;
import com.xgdt.dx12.particle.GpuParticleConfig;
import com.xgdt.dx12.particle.GpuParticleManager;
import com.xgdt.dx12.particle.ParticleExtractGuard;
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
        if (!GpuParticleConfig.shouldUseGpuParticles()) {
            return;
        }

        Quaternionf q = DX12_SCRATCH_QUAT.get();
        q.identity();
        this.getFacingCameraMode().setRotation(q, camera, partialTick);
        if (this.roll != 0.0f) {
            q.rotateZ(Mth.lerp(partialTick, this.oRoll, this.roll));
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
}
