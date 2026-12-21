package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.PerfClock;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Per-particle packed light cache gated by {@link Dx12Config#isParticleLightCache()}.
 *
 * <p>Caches {@code (PerfClock.tick, blockX, blockY, blockZ, packedLight)} on each
 * {@link Particle} instance and reuses a static {@link BlockPos.MutableBlockPos} on the
 * render thread to avoid per-call {@code BlockPos.containing(x, y, z)} allocations and
 * redundant world light lookups within the same tick and block cell.
 */
@Mixin(Particle.class)
public abstract class ParticleLightCacheMixin {

    @Unique
    private static final int DX12_DEFAULT_FULL_LIGHT = 15728640;

    // Reused on the render thread to avoid allocating a BlockPos on every cache miss.
    @Unique
    private static final BlockPos.MutableBlockPos DX12_LIGHT_POS = new BlockPos.MutableBlockPos();

    @Shadow
    @Final
    protected ClientLevel level;

    @Shadow
    protected double x;

    @Shadow
    protected double y;

    @Shadow
    protected double z;

    @Unique
    private long dx12$lightTick = -1L;

    @Unique
    private int dx12$lightX;

    @Unique
    private int dx12$lightY;

    @Unique
    private int dx12$lightZ;

    @Unique
    private int dx12$light;

    @Inject(method = "<init>(Lnet/minecraft/client/multiplayer/ClientLevel;DDD)V", at = @At("TAIL"), remap = false)
    private void dx12$resetLightCache(ClientLevel level, double x, double y, double z, CallbackInfo ci) {
        this.dx12$lightTick = -1L;
    }

    @Inject(method = "getLightCoords(F)I", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12$cachedGetLightCoords(float partialTick, CallbackInfoReturnable<Integer> cir) {
        if (!Dx12Config.getInstance().isParticleLightCache()) {
            return;
        }
        long tick = PerfClock.tick;
        int bx = Mth.floor(this.x);
        int by = Mth.floor(this.y);
        int bz = Mth.floor(this.z);
        if (this.dx12$lightTick == tick
                && this.dx12$lightX == bx
                && this.dx12$lightY == by
                && this.dx12$lightZ == bz) {
            cir.setReturnValue(this.dx12$light);
            return;
        }
        BlockPos.MutableBlockPos pos = DX12_LIGHT_POS.set(bx, by, bz);
        int light = this.level.hasChunkAt(pos)
            ? LightCoordsUtil.getLightCoords(this.level, pos)
            : DX12_DEFAULT_FULL_LIGHT;
        if (light != 0) {
            this.dx12$lightTick = tick;
            this.dx12$lightX = bx;
            this.dx12$lightY = by;
            this.dx12$lightZ = bz;
            this.dx12$light = light;
        } else {
            // Never cache 0 light (e.g. TerrainParticle spawned inside a just-broken block cell
            // before light propagation finishes); re-query on the next frame.
            this.dx12$lightTick = -1L;
        }
        cir.setReturnValue(light);
    }
}
