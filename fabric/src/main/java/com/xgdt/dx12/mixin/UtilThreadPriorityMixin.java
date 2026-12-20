package com.xgdt.dx12.mixin;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.ThreadFactory;

/**
 * Lowers vanilla background ({@code Worker-Main-*}) and IO ({@code IO-Worker-*}) pool thread
 * priorities to {@link Thread#MIN_PRIORITY} when {@link Dx12Config#isTuneVanillaThreadPriorities()}
 * is enabled, reducing OS scheduling contention with the render thread, IntegratedServer, and
 * {@code dx12-async-worker-*} threads.
 *
 * <p>Wraps the thread factories inside {@code Util#makeExecutor} and {@code Util#makeIoExecutor}
 * instead of hooking compiler-generated lambda method names, and evaluates the config flag lazily
 * when each worker thread is actually created (avoiding early {@code Util.<clinit>} coupling).
 */
@Mixin(Util.class)
public abstract class UtilThreadPriorityMixin {

    @ModifyArg(
        method = "makeExecutor",
        at = @At(
            value = "INVOKE",
            target = "Ljava/util/concurrent/ForkJoinPool;<init>(ILjava/util/concurrent/ForkJoinPool$ForkJoinWorkerThreadFactory;Ljava/lang/Thread$UncaughtExceptionHandler;Z)V"
        ),
        index = 1
    )
    private static ForkJoinPool.ForkJoinWorkerThreadFactory dx12$wrapBackgroundExecutorFactory(
        ForkJoinPool.ForkJoinWorkerThreadFactory delegate
    ) {
        return pool -> {
            ForkJoinWorkerThread thread = delegate.newThread(pool);
            if (thread != null) {
                try {
                    if (Dx12Config.getInstance().isTuneVanillaThreadPriorities()) {
                        thread.setPriority(Thread.MIN_PRIORITY);
                    }
                } catch (Throwable ignored) {
                    // Fail safe during early bootstrap
                }
            }
            return thread;
        };
    }

    @ModifyArg(
        method = "makeIoExecutor",
        at = @At(
            value = "INVOKE",
            target = "Ljava/util/concurrent/Executors;newCachedThreadPool(Ljava/util/concurrent/ThreadFactory;)Ljava/util/concurrent/ExecutorService;"
        ),
        index = 0
    )
    private static ThreadFactory dx12$wrapIoExecutorFactory(ThreadFactory delegate) {
        return runnable -> {
            Thread thread = delegate.newThread(runnable);
            if (thread != null && thread.getName().startsWith("IO-Worker-")) {
                try {
                    if (Dx12Config.getInstance().isTuneVanillaThreadPriorities()) {
                        thread.setPriority(Thread.MIN_PRIORITY);
                    }
                } catch (Throwable ignored) {
                    // Fail safe during early bootstrap
                }
            }
            return thread;
        };
    }
}
