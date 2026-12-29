package com.xgdt.dx12.mixin;

import com.xgdt.dx12.cull.OcclusionCuller;
import com.xgdt.dx12.entity.ClientTickSlicer;
import com.xgdt.dx12.entity.DistantEntityTickPolicy;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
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
    private final Consumer<Entity> dx12_directThrottleVisitor = this::dx12_visitDirectThrottled;

    @Unique
    private Entity dx12_immediatePlayer;

    @Unique
    private Entity dx12_immediateVehicle;

    @Unique
    private Entity dx12_cameraEntity;

    @Unique
    private Entity dx12_crosshairEntity;

    @Unique
    private double dx12_playerX;

    @Unique
    private double dx12_playerY;

    @Unique
    private double dx12_playerZ;

    @Unique
    private long dx12_throttleTick;

    @Unique
    private boolean dx12_hasOcclusionSnapshot;

    @Inject(method = "tickEntities", at = @At("HEAD"), cancellable = true, remap = false)
    private void dx12_sliceTickEntities(CallbackInfo ci) {
        boolean slicerOn = ClientTickSlicer.ENABLED && ClientTickSlicer.DEFAULT_SLICES > 1;
        boolean throttleOn = DistantEntityTickPolicy.ENABLED && DistantEntityTickPolicy.DEFAULT_DIVISOR > 1;
        if (!slicerOn && !throttleOn) {
            return;
        }
        ClientLevel self = (ClientLevel) (Object) this;
        LocalPlayer player = this.minecraft.player;
        this.dx12_immediatePlayer = player;
        this.dx12_immediateVehicle = player != null ? player.getRootVehicle() : null;
        if (throttleOn) {
            this.dx12_cameraEntity = this.minecraft.getCameraEntity();
            this.dx12_crosshairEntity = this.minecraft.crosshairPickEntity;
            if (player != null) {
                this.dx12_playerX = player.getX();
                this.dx12_playerY = player.getY();
                this.dx12_playerZ = player.getZ();
            }
            this.dx12_throttleTick = DistantEntityTickPolicy.beginSharedTick(self);
            this.dx12_hasOcclusionSnapshot = OcclusionCuller.hasEntitySnapshot();
        }

        if (!slicerOn) {
            try {
                this.tickingEntities.forEach(this.dx12_directThrottleVisitor);
            } finally {
                this.dx12_clearFrameRefs();
            }
            ci.cancel();
            return;
        }

        ClientTickSlicer.beginSharedTick(self, this.dx12_deferredTicker);
        try {
            this.tickingEntities.forEach(this.dx12_enqueueOrTick);
        } finally {
            this.dx12_clearFrameRefs();
        }
        ClientTickSlicer.finishSharedEnqueue();
        ci.cancel();
    }

    @Unique
    private void dx12_clearFrameRefs() {
        this.dx12_immediatePlayer = null;
        this.dx12_immediateVehicle = null;
        this.dx12_cameraEntity = null;
        this.dx12_crosshairEntity = null;
        this.dx12_hasOcclusionSnapshot = false;
    }

    @Unique
    private boolean dx12_shouldThrottleEntity(Entity entity) {
        if (!DistantEntityTickPolicy.ENABLED || this.dx12_immediatePlayer == null) {
            return false;
        }
        boolean exempt = entity == this.dx12_immediatePlayer
            || entity == this.dx12_immediateVehicle
            || entity == this.dx12_cameraEntity
            || entity == this.dx12_crosshairEntity
            || entity.isCurrentlyGlowing()
            || entity instanceof Player
            || entity instanceof Projectile
            || entity instanceof EnderDragon
            || entity instanceof WitherBoss
            || (this.dx12_immediateVehicle != null && entity.getRootVehicle() == this.dx12_immediateVehicle);
        if (exempt) {
            return false;
        }
        double dx = entity.getX() - this.dx12_playerX;
        double dy = entity.getY() - this.dx12_playerY;
        double dz = entity.getZ() - this.dx12_playerZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        boolean occluded = this.dx12_hasOcclusionSnapshot
            && !DistantEntityTickPolicy.isBeyondThreshold(distSq)
            && OcclusionCuller.isEntityOccludedReadOnly(entity.getId());
        return DistantEntityTickPolicy.shouldSkipShared(
            entity.getId(), distSq, occluded, false, this.dx12_throttleTick);
    }

    @Unique
    private static void dx12_snapIfWaking(Entity entity) {
        if (DistantEntityTickPolicy.consumeSharedWasSkipped(entity.getId())) {
            entity.xo = entity.getX();
            entity.yo = entity.getY();
            entity.zo = entity.getZ();
            entity.xRotO = entity.getXRot();
            entity.yRotO = entity.getYRot();
        }
    }

    @Unique
    private void dx12_visitDirectThrottled(Entity entity) {
        if (entity.isRemoved() || entity.isPassenger() || this.tickRateManager.isEntityFrozen(entity)) {
            return;
        }
        if (this.dx12_shouldThrottleEntity(entity)) {
            return;
        }
        dx12_snapIfWaking(entity);
        ((ClientLevel) (Object) this).guardEntityTick(this.dx12_tickNonPassenger, entity);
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
        if (this.dx12_shouldThrottleEntity(entity)) {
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
        dx12_snapIfWaking(entity);
        ((ClientLevel) (Object) this).guardEntityTick(this.dx12_tickNonPassenger, entity);
    }
}
