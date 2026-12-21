package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.ClientTickSlicer;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityTickList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Time-slices non-player entity ticking in {@link ClientLevel#tickEntities()} across render
 * frames within each 20 Hz tick. {@link LocalPlayer} and its root vehicle (plus passengers)
 * always tick immediately on the tick frame for zero input/camera lag.
 */
@Mixin(ClientLevel.class)
public abstract class ClientTickSlicerMixin {

    @Shadow
    @Final
    private EntityTickList tickingEntities;

    @Shadow
    @Final
    private TickRateManager tickRateManager;

    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    public abstract void tickNonPassenger(Entity entity);

    @Unique
    private final Consumer<Entity> dx12_tickNonPassenger = this::tickNonPassenger;

    @Unique
    private final Consumer<Object> dx12_deferredTicker = this::dx12_tickDeferred;

    @Unique
    private final Consumer<Entity> dx12_enqueueOrTick = this::dx12_visitEntity;

    @Unique
    private Entity dx12_immediatePlayer;

    @Unique
    private Entity dx12_immediateVehicle;

    @Inject(method = "tickEntities", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_sliceTickEntities(CallbackInfo ci) {
        if (!ClientTickSlicer.ENABLED || ClientTickSlicer.DEFAULT_SLICES <= 1) {
            return;
        }
        ClientLevel self = (ClientLevel) (Object) this;
        LocalPlayer player = this.minecraft.player;
        this.dx12_immediatePlayer = player;
        this.dx12_immediateVehicle = player != null ? player.getRootVehicle() : null;

        ClientTickSlicer.beginSharedTick(self, this.dx12_deferredTicker);
        try {
            this.tickingEntities.forEach(this.dx12_enqueueOrTick);
        } finally {
            this.dx12_immediatePlayer = null;
            this.dx12_immediateVehicle = null;
        }
        ClientTickSlicer.finishSharedEnqueue();
        ci.cancel();
    }

    @Unique
    private void dx12_visitEntity(Entity entity) {
        if (entity.isRemoved() || entity.isPassenger() || this.tickRateManager.isEntityFrozen(entity)) {
            return;
        }
        if (entity == this.dx12_immediatePlayer || entity == this.dx12_immediateVehicle) {
            ((ClientLevel) (Object) this).guardEntityTick(this.dx12_tickNonPassenger, entity);
            return;
        }
        ClientTickSlicer.enqueueShared(entity);
    }

    @Unique
    private void dx12_tickDeferred(Object obj) {
        Entity entity = (Entity) obj;
        if (entity.isRemoved() || entity.isPassenger() || this.tickRateManager.isEntityFrozen(entity)) {
            return;
        }
        ((ClientLevel) (Object) this).guardEntityTick(this.dx12_tickNonPassenger, entity);
    }
}
