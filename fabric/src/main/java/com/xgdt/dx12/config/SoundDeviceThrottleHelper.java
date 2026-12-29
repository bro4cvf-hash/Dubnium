package com.xgdt.dx12.config;

/**
 * Pure policy helper for throttling {@code SoundEngine}'s {@code DeviceTracker.tick()}
 * polling from 20 Hz to 1 Hz (every 20 ticks).
 *
 * <p>Tick 0 always polls immediately, and callers reset the counter on {@code reload()}.
 * Controlled by {@code -Ddx12.soundDeviceThrottle} (default {@code true}).
 */
public final class SoundDeviceThrottleHelper {
    public static final boolean ENABLED =
        Boolean.parseBoolean(System.getProperty("dx12.soundDeviceThrottle", "true"));

    public static final int POLL_INTERVAL_TICKS = 20;

    private SoundDeviceThrottleHelper() {}

    public static boolean shouldPoll(int tickInWindow) {
        return tickInWindow == 0;
    }

    public static int nextTick(int tickInWindow) {
        int next = tickInWindow + 1;
        return next >= POLL_INTERVAL_TICKS ? 0 : next;
    }
}
