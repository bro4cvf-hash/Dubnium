package com.xgdt.dx12.mixin;

import com.xgdt.dx12.world.AnimateTickSlicer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Time-slices the fixed 667-pair {@link ClientLevel#animateTick(int, int, int)} loop across
 * render frames using a reusable {@link BlockPos.MutableBlockPos} and {@link RandomSource}.
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelAnimateTickSlicerMixin implements AnimateTickSlicer.SlicedLevel {

    @Shadow
    private Block getMarkerParticleTarget() {
        throw new AssertionError();
    }

    @Shadow
    public abstract void doAnimateTick(
        int x,
        int y,
        int z,
        int radius,
        RandomSource random,
        Block markerTarget,
        BlockPos.MutableBlockPos pos);

    @Unique
    private final BlockPos.MutableBlockPos dx12_animPos = new BlockPos.MutableBlockPos();

    @Unique
    private RandomSource dx12_animRandom;

    @Unique
    private final AnimateTickSlicer.PairTicker dx12_animPairTicker = this::dx12_tickAnimPair;

    @Inject(method = "animateTick(III)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_sliceAnimateTick(int x, int y, int z, CallbackInfo ci) {
        if (!AnimateTickSlicer.ENABLED || AnimateTickSlicer.DEFAULT_SLICES <= 1) {
            return;
        }
        if (this.dx12_animRandom == null) {
            this.dx12_animRandom = RandomSource.createThreadLocalInstance();
        }
        AnimateTickSlicer.beginSharedTick(
            this, x, y, z, this.getMarkerParticleTarget(), this.dx12_animPairTicker);
        ci.cancel();
    }

    @Override
    @Unique
    public int dx12_drainAnimateTickSlice() {
        return dx12_drainAnimateTickSlice(0L);
    }

    @Override
    @Unique
    public int dx12_drainAnimateTickSlice(long deadlineNs) {
        if (this.dx12_animRandom == null) {
            return 0;
        }
        return AnimateTickSlicer.drainSharedSlice(this, this.dx12_animPairTicker, deadlineNs);
    }

    @Unique
    private void dx12_tickAnimPair(int x, int y, int z, Object markerTarget) {
        Block target = (Block) markerTarget;
        this.doAnimateTick(x, y, z, 16, this.dx12_animRandom, target, this.dx12_animPos);
        this.doAnimateTick(x, y, z, 32, this.dx12_animRandom, target, this.dx12_animPos);
    }
}
