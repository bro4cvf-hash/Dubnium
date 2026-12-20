package com.xgdt.dx12.particle;

import java.util.Collection;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * Parallel extraction coordinator for vanilla-only {@code QuadParticleGroup} batches (Polydium port).
 *
 * <p>Uses a lazy daemon {@link ForkJoinPool} with {@link AtomicInteger} work-stealing and
 * bounded spin-waiting ({@value #SPIN_LIMIT} spins before {@link Thread#yield()}).
 *
 * <p>Pure Java: contains no Minecraft class references so unit tests can exercise all scheduling
 * and validation logic without bootstrapping Minecraft.
 */
public final class ParticleParallelExtract {

    public static final int WORKERS = clampWorkers(Runtime.getRuntime().availableProcessors());
    public static final int MIN_PER_TASK = 1024;
    public static final int CHUNK_SIZE = 512;
    public static final int MAX_CHUNKS = 32;
    public static final int SPIN_LIMIT = 4096;

    private static final String VANILLA_PREFIX = "net.minecraft.";

    private ParticleParallelExtract() {}

    /** Clamps worker count to {@code [0, 6]} using {@code cores - 2}. */
    public static int clampWorkers(int cores) {
        return Math.max(0, Math.min(6, cores - 2));
    }

    /** Returns {@code true} if {@code className} belongs to vanilla {@code net.minecraft.*}. */
    public static boolean vanillaOnlyClassName(String className) {
        return className != null && className.startsWith(VANILLA_PREFIX);
    }

    /**
     * Returns {@code true} iff {@code particles} is non-null, non-empty, and every element's runtime
     * class name starts with {@code net.minecraft.}.
     */
    public static boolean vanillaOnly(Object[] particles) {
        if (particles == null || particles.length == 0) {
            return false;
        }
        for (int i = 0; i < particles.length; i++) {
            Object p = particles[i];
            if (p == null || !vanillaOnlyClassName(p.getClass().getName())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} iff {@code particles} is non-null, non-empty, and every element's runtime
     * class name starts with {@code net.minecraft.}.
     */
    public static boolean vanillaOnly(Collection<?> particles) {
        if (particles == null || particles.isEmpty()) {
            return false;
        }
        for (Object p : particles) {
            if (p == null || !vanillaOnlyClassName(p.getClass().getName())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Computes chunk size for {@code total} particles: at least {@value #CHUNK_SIZE}, enlarged when
     * needed so the total chunk count never exceeds {@value #MAX_CHUNKS}.
     */
    public static int computeChunkSize(int total) {
        if (total <= 0) {
            return CHUNK_SIZE;
        }
        int capped = (total + MAX_CHUNKS - 1) / MAX_CHUNKS;
        return Math.max(CHUNK_SIZE, capped);
    }

    /** Returns the number of chunks needed to cover {@code total} items of size {@code chunkSize}. */
    public static int computeChunkCount(int total, int chunkSize) {
        if (total <= 0 || chunkSize <= 0) {
            return 0;
        }
        return (total + chunkSize - 1) / chunkSize;
    }

    /**
     * Executes {@code task} for chunk indices {@code 0..chunkCount - 1} using the configured
     * {@link #WORKERS} daemon pool and {@link AtomicInteger} work-stealing.
     */
    public static void executeWorkStealing(int chunkCount, IntConsumer task) {
        executeWorkStealing(chunkCount, WORKERS, task);
    }

    /**
     * Executes {@code task} for chunk indices {@code 0..chunkCount - 1} using up to
     * {@code workerCount} pool workers plus the calling thread, waiting until all chunks complete.
     */
    public static void executeWorkStealing(int chunkCount, int workerCount, IntConsumer task) {
        if (chunkCount <= 0 || task == null) {
            return;
        }
        if (workerCount <= 0 || chunkCount == 1) {
            for (int i = 0; i < chunkCount; i++) {
                task.accept(i);
            }
            return;
        }

        int submitCount = Math.min(workerCount, chunkCount - 1);
        AtomicInteger nextChunk = new AtomicInteger(0);
        AtomicInteger remaining = new AtomicInteger(chunkCount);

        Runnable worker = () -> {
            int idx;
            while ((idx = nextChunk.getAndIncrement()) < chunkCount) {
                try {
                    task.accept(idx);
                } finally {
                    remaining.decrementAndGet();
                }
            }
        };

        ForkJoinPool pool = PoolHolder.POOL;
        for (int i = 0; i < submitCount; i++) {
            pool.execute(worker);
        }

        // Calling thread also steals chunks to avoid wasting the render thread while waiting.
        worker.run();

        int spins = 0;
        while (remaining.get() > 0) {
            if (spins < SPIN_LIMIT) {
                Thread.onSpinWait();
                spins++;
            } else {
                Thread.yield();
            }
        }
    }

    private static final class PoolHolder {
        private static final AtomicInteger THREAD_ID = new AtomicInteger(1);

        static final ForkJoinPool POOL = new ForkJoinPool(
            Math.max(1, WORKERS),
            pool -> {
                ForkJoinWorkerThread thread = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
                thread.setDaemon(true);
                thread.setName("DX12-ParticleExtract-" + THREAD_ID.getAndIncrement());
                return thread;
            },
            null,
            false
        );
    }
}
