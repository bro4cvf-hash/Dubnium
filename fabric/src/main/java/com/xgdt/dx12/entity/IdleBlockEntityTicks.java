package com.xgdt.dx12.entity;

import com.xgdt.dx12.config.Dx12Config;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Port of Polydium's IdleBlockEntityTicks optimization (Wave 2F).
 *
 * <p>Skips client-side no-op ticks for settled spawners and chest lids:
 * <ul>
 *   <li>{@code SpawnerBlockEntity} / {@code BaseSpawner.clientTick}: skip when
 *       {@code oSpin} and {@code spin} are raw-bit-equal and no player is within range.
 *       (MC 26.2 stores {@code BaseSpawner.spin} / {@code oSpin} as {@code double}.)</li>
 *   <li>{@code ChestBlockEntity} / {@code TrappedChestBlockEntity} / {@code EnderChestBlockEntity}
 *       via {@code ChestLidController.tickLid}: skip when the lid is not moving and
 *       {@code oOpenness} and {@code openness} are raw-bit-equal. Auto-disabled if
 *       {@code lithium} or {@code obe} is loaded.</li>
 * </ul>
 */
public final class IdleBlockEntityTicks {

    private static final boolean CHEST_COMPAT_DISABLED;

    static {
        boolean disabled = false;
        try {
            FabricLoader loader = FabricLoader.getInstance();
            disabled = loader.isModLoaded("lithium") || loader.isModLoaded("obe");
        } catch (Throwable ignored) {
            // Keep safe for headless / pure-Java unit tests without FabricLoader.
        }
        CHEST_COMPAT_DISABLED = disabled;
    }

    private IdleBlockEntityTicks() {
    }

    public static boolean isEnabled() {
        return Dx12Config.getInstance().isIdleBeTicks();
    }

    public static boolean isChestCompatDisabled() {
        return CHEST_COMPAT_DISABLED;
    }

    public static boolean isChestTickSkipEnabled() {
        return !CHEST_COMPAT_DISABLED && isEnabled();
    }

    public static boolean isFloatBitsEqual(float a, float b) {
        return Float.floatToRawIntBits(a) == Float.floatToRawIntBits(b);
    }

    public static boolean isDoubleBitsEqual(double a, double b) {
        return Double.doubleToRawLongBits(a) == Double.doubleToRawLongBits(b);
    }

    public static boolean isChestLidMoving(boolean shouldBeOpen, float openness) {
        return (!shouldBeOpen && openness > 0.0F) || (shouldBeOpen && openness < 1.0F);
    }

    public static boolean isChestLidIdle(boolean shouldBeOpen, float oOpenness, float openness) {
        return !isChestLidMoving(shouldBeOpen, openness) && isFloatBitsEqual(oOpenness, openness);
    }

    public static boolean shouldSkipChestLidTick(
            boolean isClientSide,
            boolean compatDisabled,
            boolean enabled,
            boolean shouldBeOpen,
            float oOpenness,
            float openness
    ) {
        return isClientSide && !compatDisabled && enabled && isChestLidIdle(shouldBeOpen, oOpenness, openness);
    }

    public static boolean shouldSkipSpawnerTick(
            boolean isClientSide,
            boolean enabled,
            double oSpin,
            double spin,
            boolean nearPlayer
    ) {
        return isClientSide && enabled && isDoubleBitsEqual(oSpin, spin) && !nearPlayer;
    }

    public static boolean shouldSkipSpawnerTick(
            boolean isClientSide,
            boolean enabled,
            float oSpin,
            float spin,
            boolean nearPlayer
    ) {
        return isClientSide && enabled && isFloatBitsEqual(oSpin, spin) && !nearPlayer;
    }
}
