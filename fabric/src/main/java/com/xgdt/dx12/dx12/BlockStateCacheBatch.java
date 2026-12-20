package com.xgdt.dx12.dx12;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.WeatheringCopper;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;

/**
 * Batches and parallelizes {@link BlockState#initCache()} calls during {@code Blocks.<clinit>}.
 *
 * <p>MC 26.2 safety notes (verified via {@code javap} on {@code minecraft-merged-26.2.jar}):
 * <ul>
 *   <li>{@code Block.BLOCK_STATE_REGISTRY.add(state)} remains on the main thread in exact
 *       vanilla order so numeric block-state IDs are unchanged.</li>
 *   <li>{@code FlowerPotBlock#isRandomlyTicking} reads {@code Blocks.POTTED_OPEN_EYEBLOSSOM}
 *       and {@code Blocks.POTTED_CLOSED_EYEBLOSSOM}. Executing those reads on a
 *       {@code ForkJoinPool.commonPool()} worker while the main thread still holds the
 *       {@code Blocks} {@code <clinit>} initialization lock would deadlock the JVM. All
 *       {@link FlowerPotBlock} states are therefore initialized synchronously on the main
 *       thread.</li>
 *   <li>{@code Block.SHAPE_FULL_BLOCK_CACHE} is a thread-safe Guava {@code LoadingCache}.
 *       {@code VoxelShape.getFaceShape} uses benign racy memoization of pure immutable
 *       slice shapes into {@code VoxelShape.faces}.</li>
 * </ul>
 *
 * <p>Gated by {@link Dx12Config#isBlockStateCacheBatch()}.
 */
public final class BlockStateCacheBatch {

    private static final int PARALLEL_THRESHOLD = 64;

    private static List<BlockState> deferred;
    private static Boolean enabled;

    private BlockStateCacheBatch() {}

    /**
     * Called from {@code Blocks.<clinit>} in place of {@code state.initCache()}.
     */
    public static void deferOrInit(BlockState state) {
        if (!isEnabled()) {
            state.initCache();
            return;
        }
        // Avoid JVM <clinit> deadlocks: FlowerPotBlock#isRandomlyTicking and WeatheringCopper.getNext
        // read static fields on Blocks (via memoized supplier lock in WeatheringCopper), which would
        // deadlock ForkJoinPool workers while the main thread holds the Blocks <clinit> monitor.
        if (state.getBlock() instanceof FlowerPotBlock || state.getBlock() instanceof WeatheringCopper) {
            state.initCache();
            return;
        }
        List<BlockState> list = deferred;
        if (list == null) {
            list = new ArrayList<>(32_768);
            deferred = list;
        }
        list.add(state);
    }

    /**
     * Flushes all deferred {@link BlockState#initCache()} calls at the tail of
     * {@code Blocks.<clinit>}, propagating the caller's context {@link ClassLoader}.
     */
    public static void flush() {
        List<BlockState> batch = deferred;
        deferred = null;
        if (batch == null || batch.isEmpty()) {
            return;
        }
        if (batch.size() < PARALLEL_THRESHOLD) {
            for (BlockState state : batch) {
                state.initCache();
            }
            return;
        }

        final ClassLoader contextCl = Thread.currentThread().getContextClassLoader();
        batch.parallelStream().forEach(state -> {
            Thread worker = Thread.currentThread();
            ClassLoader prev = worker.getContextClassLoader();
            if (prev != contextCl) {
                worker.setContextClassLoader(contextCl);
            }
            try {
                state.initCache();
            } finally {
                if (prev != contextCl) {
                    worker.setContextClassLoader(prev);
                }
            }
        });
    }

    private static boolean isEnabled() {
        Boolean cached = enabled;
        if (cached != null) {
            return cached;
        }
        boolean value = Dx12Config.getInstance().isBlockStateCacheBatch();
        enabled = value;
        return value;
    }
}
