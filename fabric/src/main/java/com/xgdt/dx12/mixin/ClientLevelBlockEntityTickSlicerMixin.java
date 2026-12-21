package com.xgdt.dx12.mixin;

import com.xgdt.dx12.world.BlockEntityTickSlicer;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Client-only intra-tick time-slicer for {@link Level#tickBlockEntities()}.
 *
 * <p>Strictly guarded by {@code instanceof ClientLevel} so integrated singleplayer
 * {@code ServerLevel} block entity ticking is never sliced.
 */
@Mixin(Level.class)
public abstract class ClientLevelBlockEntityTickSlicerMixin implements BlockEntityTickSlicer.SlicedLevel {

    @Shadow
    @Final
    protected List<TickingBlockEntity> blockEntityTickers;

    @Shadow
    @Final
    private List<TickingBlockEntity> pendingBlockEntityTickers;

    @Shadow
    private boolean tickingBlockEntities;

    @Shadow
    public abstract TickRateManager tickRateManager();

    @Shadow
    public abstract boolean shouldTickBlocksAt(BlockPos pos);

    @Unique
    private final Consumer<Object> dx12_beTicker = this::dx12_tickOneBlockEntity;

    @Inject(method = "tickBlockEntities()V", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_sliceBlockEntities(CallbackInfo ci) {
        if (!BlockEntityTickSlicer.ENABLED || BlockEntityTickSlicer.DEFAULT_SLICES <= 1) {
            return;
        }
        if (!((Object) this instanceof ClientLevel)) {
            return;
        }
        this.tickingBlockEntities = true;
        try {
            BlockEntityTickSlicer.beginSharedTick(this, this.dx12_beTicker);
            if (!this.pendingBlockEntityTickers.isEmpty()) {
                this.blockEntityTickers.addAll(this.pendingBlockEntityTickers);
                this.pendingBlockEntityTickers.clear();
            }
            Iterator<TickingBlockEntity> it = this.blockEntityTickers.iterator();
            while (it.hasNext()) {
                TickingBlockEntity ticker = it.next();
                if (ticker.isRemoved()) {
                    it.remove();
                } else {
                    BlockEntityTickSlicer.enqueueShared(ticker);
                }
            }
            BlockEntityTickSlicer.finishSharedEnqueue();
        } finally {
            this.tickingBlockEntities = false;
        }
        ci.cancel();
    }

    @Override
    @Unique
    public int dx12_drainBlockEntitySlice() {
        return dx12_drainBlockEntitySlice(0L);
    }

    @Override
    @Unique
    public int dx12_drainBlockEntitySlice(long deadlineNs) {
        if (!((Object) this instanceof ClientLevel)) {
            return 0;
        }
        this.tickingBlockEntities = true;
        try {
            return BlockEntityTickSlicer.drainSharedSlice(this, deadlineNs);
        } finally {
            this.tickingBlockEntities = false;
        }
    }

    @Unique
    private void dx12_tickOneBlockEntity(Object obj) {
        TickingBlockEntity ticker = (TickingBlockEntity) obj;
        if (!ticker.isRemoved()
                && this.tickRateManager().runsNormally()
                && this.shouldTickBlocksAt(ticker.getPos())) {
            ticker.tick();
        }
    }
}
