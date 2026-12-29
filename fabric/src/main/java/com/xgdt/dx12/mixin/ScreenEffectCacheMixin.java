package com.xgdt.dx12.mixin;

import java.lang.ref.WeakReference;
import net.minecraft.client.renderer.ScreenEffectRenderer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wave 17C (DISABLED for MC 26.3 — removed from {@code gl4dx12.mixins.json}):
 * Per-tick + exact block-corner cache for {@code ScreenEffectRenderer.getViewBlockingState(Player)}.
 *
 * <p>TODO(26.3): {@code getViewBlockingState} moved to
 * {@code net.minecraft.client.renderer.extract.LevelExtractor#getViewBlockingState(LocalPlayer, Frustum)}
 * and now intersects with {@code frustum.getNearPlaneBounds().move(player.getEyePosition())}.
 * Because the result now depends on camera orientation/frustum every frame, the old cache key
 * {@code (level, playerId, tickCount, minX, maxX, minY, maxY, minZ, maxZ)} is no longer exact.
 *
 * <p>MC 26.2 bytecode checks the 8 corners of the player's eye bounding box:
 * {@code x ± 0.5f * bbWidth * 0.8f}, {@code eyeY ± 0.5f * 0.1f * scale},
 * {@code z ± 0.5f * bbWidth * 0.8f} via {@code Level.getBlockState(MutableBlockPos)}.
 * Caching keyed on {@code (level, playerId, tickCount, minX, maxX, minY, maxY, minZ, maxZ)}
 * matches the exact 8 sampled {@code BlockPos} coordinates while cutting
 * {@code PalettedContainer.get} calls from every frame down to at most once per game tick
 * (20 Hz, 50 ms) when stationary or moving within the same block bounds.
 */
@Mixin(ScreenEffectRenderer.class)
public abstract class ScreenEffectCacheMixin {
    @Unique
    private static final Dx12ViewBlockingCache DX12_CACHE = new Dx12ViewBlockingCache();

    @Unique
    private static boolean dx12_storeOnReturn;

    @Unique
    private static WeakReference<Level> dx12_pendingLevelRef;

    @Unique
    private static int dx12_pendingPlayerId;

    @Unique
    private static int dx12_pendingTickCount;

    @Unique
    private static int dx12_pendingMinX;

    @Unique
    private static int dx12_pendingMaxX;

    @Unique
    private static int dx12_pendingMinY;

    @Unique
    private static int dx12_pendingMaxY;

    @Unique
    private static int dx12_pendingMinZ;

    @Unique
    private static int dx12_pendingMaxZ;

    @Inject(
            method = "getViewBlockingState(Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false)
    private static void dx12_getViewBlockingStateHead(
            Player player, CallbackInfoReturnable<BlockState> cir) {
        dx12_storeOnReturn = false;
        if (player == null || player.noPhysics) {
            return;
        }
        Level level = player.level();
        if (level == null) {
            return;
        }

        double halfWidth = (double) (0.5f * player.getBbWidth() * 0.8f);
        double halfHeight = (double) (0.5f * 0.1f * player.getScale());
        double x = player.getX();
        double eyeY = player.getEyeY();
        double z = player.getZ();

        int minX = Mth.floor(x - halfWidth);
        int maxX = Mth.floor(x + halfWidth);
        int minY = Mth.floor(eyeY - halfHeight);
        int maxY = Mth.floor(eyeY + halfHeight);
        int minZ = Mth.floor(z - halfWidth);
        int maxZ = Mth.floor(z + halfWidth);

        int playerId = player.getId();
        int tickCount = player.tickCount;

        if (DX12_CACHE.matches(level, playerId, tickCount, minX, maxX, minY, maxY, minZ, maxZ)) {
            cir.setReturnValue(DX12_CACHE.state);
            return;
        }

        WeakReference<Level> existingRef = DX12_CACHE.levelRef;
        dx12_pendingLevelRef = (existingRef != null && existingRef.get() == level)
                ? existingRef
                : new WeakReference<>(level);
        dx12_pendingPlayerId = playerId;
        dx12_pendingTickCount = tickCount;
        dx12_pendingMinX = minX;
        dx12_pendingMaxX = maxX;
        dx12_pendingMinY = minY;
        dx12_pendingMaxY = maxY;
        dx12_pendingMinZ = minZ;
        dx12_pendingMaxZ = maxZ;
        dx12_storeOnReturn = true;
    }

    @Inject(
            method = "getViewBlockingState(Lnet/minecraft/world/entity/player/Player;)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("RETURN"),
            remap = false)
    private static void dx12_getViewBlockingStateReturn(
            Player player, CallbackInfoReturnable<BlockState> cir) {
        if (!dx12_storeOnReturn) {
            return;
        }
        dx12_storeOnReturn = false;
        WeakReference<Level> levelRef = dx12_pendingLevelRef;
        dx12_pendingLevelRef = null;
        if (levelRef == null) {
            return;
        }
        DX12_CACHE.set(
                levelRef,
                dx12_pendingPlayerId,
                dx12_pendingTickCount,
                dx12_pendingMinX,
                dx12_pendingMaxX,
                dx12_pendingMinY,
                dx12_pendingMaxY,
                dx12_pendingMinZ,
                dx12_pendingMaxZ,
                cir.getReturnValue());
    }

    @Unique
    private static final class Dx12ViewBlockingCache {
        boolean valid;
        WeakReference<Level> levelRef;
        int playerId;
        int tickCount;
        int minX;
        int maxX;
        int minY;
        int maxY;
        int minZ;
        int maxZ;
        BlockState state;

        void set(
                WeakReference<Level> levelRef,
                int playerId,
                int tickCount,
                int minX,
                int maxX,
                int minY,
                int maxY,
                int minZ,
                int maxZ,
                BlockState state) {
            this.levelRef = levelRef;
            this.playerId = playerId;
            this.tickCount = tickCount;
            this.minX = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.minZ = minZ;
            this.maxZ = maxZ;
            this.state = state;
            this.valid = true;
        }

        boolean matches(
                Level level,
                int playerId,
                int tickCount,
                int minX,
                int maxX,
                int minY,
                int maxY,
                int minZ,
                int maxZ) {
            return this.valid
                    && this.tickCount == tickCount
                    && this.playerId == playerId
                    && this.minX == minX
                    && this.maxX == maxX
                    && this.minY == minY
                    && this.maxY == maxY
                    && this.minZ == minZ
                    && this.maxZ == maxZ
                    && this.levelRef.get() == level;
        }
    }
}
