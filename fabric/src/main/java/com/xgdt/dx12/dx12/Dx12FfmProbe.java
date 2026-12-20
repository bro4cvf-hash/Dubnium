package com.xgdt.dx12.dx12;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Optional;

/**
 * Pure opt-in (-Ddx12.ffm=true, default false) Java 25 Project Panama FFM
 * downcall microbenchmark/probe utility comparing FFM downcallHandle overhead
 * against a trivial JNI/Java baseline.
 *
 * <p>Zero side effects when disabled: no Linker lookup, no native library load,
 * and no state initialized unless explicitly enabled and invoked.
 */
public final class Dx12FfmProbe {

    public static final boolean ENABLED = Boolean.getBoolean("dx12.ffm");

    private static volatile boolean initialized;
    private static volatile boolean available;
    private static volatile boolean failed;
    private static volatile String lastError = "";
    private static volatile MethodHandle absHandle;

    private Dx12FfmProbe() {
    }

    public record Result(
        boolean enabled,
        boolean available,
        boolean failed,
        int iterations,
        double ffmNsPerCall,
        double baselineNsPerCall,
        int sink,
        String error
    ) {
    }

    public static boolean isEnabled() {
        return ENABLED;
    }

    public static boolean isAvailable() {
        return available;
    }

    public static boolean hasFailed() {
        return failed;
    }

    public static String getLastError() {
        return lastError;
    }

    /**
     * Lazily initializes a safe zero-side-effect CRT downcall handle (`abs(int)`).
     * Never throws; sets {@code failed = true} on any {@link Throwable} (e.g.
     * missing {@code --enable-native-access}, unsupported platform, or missing symbol).
     */
    public static boolean ensureInitialized() {
        if (!ENABLED) {
            return false;
        }
        if (initialized) {
            return available;
        }
        synchronized (Dx12FfmProbe.class) {
            if (initialized) {
                return available;
            }
            initialized = true;
            try {
                Linker linker = Linker.nativeLinker();
                SymbolLookup lookup = linker.defaultLookup();
                Optional<MemorySegment> sym = lookup.find("abs");
                if (sym.isEmpty()) {
                    failed = true;
                    lastError = "defaultLookup().find(\"abs\") returned empty";
                    return false;
                }
                FunctionDescriptor desc = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT);
                absHandle = linker.downcallHandle(sym.get(), desc);
                available = true;
                return true;
            } catch (Throwable t) {
                failed = true;
                lastError = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
                return false;
            }
        }
    }

    /**
     * Runs a small microbenchmark comparing FFM downcallHandle overhead against
     * a baseline call. Safe no-op when {@code -Ddx12.ffm=true} is not set.
     */
    public static Result runBenchmark(int iterations) {
        if (!ENABLED) {
            return new Result(false, false, false, 0, 0.0, 0.0, 0, "disabled (-Ddx12.ffm!=true)");
        }
        if (iterations <= 0) {
            return new Result(true, available, failed, 0, 0.0, 0.0, 0, "iterations <= 0");
        }
        if (!ensureInitialized() || absHandle == null) {
            return new Result(true, false, failed, 0, 0.0, 0.0, 0, lastError);
        }
        try {
            MethodHandle mh = absHandle;
            int sink = 0;
            // Warmup
            for (int i = 0; i < 4096; i++) {
                sink ^= (int) mh.invokeExact((i & 1) == 0 ? -i : i);
            }
            long t0 = System.nanoTime();
            for (int i = 0; i < iterations; i++) {
                sink ^= (int) mh.invokeExact((i & 1) == 0 ? -i : i);
            }
            long t1 = System.nanoTime();

            for (int i = 0; i < 4096; i++) {
                sink ^= Math.abs((i & 1) == 0 ? -i : i);
            }
            long t2 = System.nanoTime();
            for (int i = 0; i < iterations; i++) {
                sink ^= Math.abs((i & 1) == 0 ? -i : i);
            }
            long t3 = System.nanoTime();

            double ffmNs = (t1 - t0) / (double) iterations;
            double baseNs = (t3 - t2) / (double) iterations;
            return new Result(true, true, false, iterations, ffmNs, baseNs, sink, "");
        } catch (Throwable t) {
            failed = true;
            lastError = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            return new Result(true, false, true, 0, 0.0, 0.0, 0, lastError);
        }
    }
}
