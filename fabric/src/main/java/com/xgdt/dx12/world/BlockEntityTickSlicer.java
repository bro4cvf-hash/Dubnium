package com.xgdt.dx12.world;

import com.xgdt.dx12.entity.ClientTickSlicer;
import java.util.function.Consumer;

/**
 * Client-only intra-tick time-slicer for {@code ClientLevel.tickBlockEntities()}.
 *
 * <p>Reuses {@link ClientTickSlicer} with independent toggle/slice configuration.
 * The mixin strictly guards {@code instanceof ClientLevel} so integrated singleplayer
 * {@code ServerLevel} block entity ticking is never sliced.
 *
 * <p>Toggle via {@code -Ddx12.beTickSlicer=false} and tune slice count via
 * {@code -Ddx12.beTickSlices=N} (default {@code 8}, clamped to {@code 1..32}).
 */
public final class BlockEntityTickSlicer {

    public static final boolean ENABLED =
        ClientTickSlicer.resolveEnabled(System.getProperty("dx12.beTickSlicer"));
    public static final int DEFAULT_SLICES =
        ClientTickSlicer.resolveSlices(System.getProperty("dx12.beTickSlices"), 8);

    private static final ClientTickSlicer<Object> SHARED = new ClientTickSlicer<>(DEFAULT_SLICES);

    private BlockEntityTickSlicer() {}

    /** Duck interface implemented by {@code ClientLevelBlockEntityTickSlicerMixin}. */
    public interface SlicedLevel {
        int dx12_drainBlockEntitySlice();

        int dx12_drainBlockEntitySlice(long deadlineNs);
    }

    public static void beginSharedTick(Object level, Consumer<Object> ticker) {
        SHARED.beginTick(level, ticker);
    }

    public static void enqueueShared(Object blockEntityTicker) {
        SHARED.enqueue(blockEntityTicker);
    }

    public static void finishSharedEnqueue() {
        SHARED.finishEnqueue();
    }

    public static int drainSharedSlice(Object level) {
        return SHARED.drainSlice(level, 0L);
    }

    public static int drainSharedSlice(Object level, long deadlineNs) {
        return SHARED.drainSlice(level, deadlineNs);
    }

    public static void clearShared() {
        SHARED.clear();
    }
}
