package com.xgdt.dx12.entity;

import java.util.Arrays;

/**
 * Pure-Java client-only distant/occluded entity tick throttling policy.
 *
 * <p>Controlled via:
 * <ul>
 *   <li>{@code -Ddx12.distantEntityTickThrottle=true} (default {@code true})</li>
 *   <li>{@code -Ddx12.distantEntityTickDist=48} (default {@code 48}, clamped {@code 16..256})</li>
 *   <li>{@code -Ddx12.distantEntityTickDivisor=4} (default {@code 4} = 5 Hz, clamped {@code 1..16})</li>
 * </ul>
 *
 * <p>Tracks skipped entity IDs in a zero-allocation primitive open-addressing hash set
 * so waking entities can snap {@code xo/yo/zo/xRotO/yRotO} once to avoid interpolation pop.
 */
public final class DistantEntityTickPolicy {

    public static final boolean ENABLED =
        ClientTickSlicer.resolveEnabled(System.getProperty("dx12.distantEntityTickThrottle"), true);
    public static final double DEFAULT_DIST =
        resolveDist(System.getProperty("dx12.distantEntityTickDist"), 48.0);
    public static final int DEFAULT_DIVISOR =
        resolveDivisor(System.getProperty("dx12.distantEntityTickDivisor"), 4);

    private static final int EMPTY = Integer.MIN_VALUE;
    private static final int TOMBSTONE = Integer.MIN_VALUE + 1;
    private static final int INITIAL_TABLE_SIZE = 256;

    private static final DistantEntityTickPolicy SHARED =
        new DistantEntityTickPolicy(ENABLED, DEFAULT_DIST, DEFAULT_DIVISOR);

    private final boolean enabled;
    private final double distSqThreshold;
    private final int divisor;
    private int[] skippedTable;
    private int skippedSize;
    private int tombstones;
    private Object activeLevel;
    private long tickCounter;

    public DistantEntityTickPolicy(boolean enabled, double distThreshold, int divisor) {
        this.enabled = enabled;
        double clampedDist = clampDist(distThreshold);
        this.distSqThreshold = clampedDist * clampedDist;
        this.divisor = clampDivisor(divisor);
        this.skippedTable = new int[INITIAL_TABLE_SIZE];
        Arrays.fill(this.skippedTable, EMPTY);
    }

    public static double resolveDist(String prop, double fallback) {
        double clampedFallback = clampDist(fallback);
        if (prop == null || prop.isBlank()) {
            return clampedFallback;
        }
        try {
            return clampDist(Double.parseDouble(prop.trim()));
        } catch (NumberFormatException ignored) {
            return clampedFallback;
        }
    }

    public static int resolveDivisor(String prop, int fallback) {
        int clampedFallback = clampDivisor(fallback);
        if (prop == null || prop.isBlank()) {
            return clampedFallback;
        }
        try {
            return clampDivisor(Integer.parseInt(prop.trim()));
        } catch (NumberFormatException ignored) {
            return clampedFallback;
        }
    }

    private static double clampDist(double dist) {
        if (Double.isNaN(dist) || dist < 16.0) {
            return 16.0;
        }
        return Math.min(dist, 256.0);
    }

    private static int clampDivisor(int div) {
        if (div < 1) {
            return 1;
        }
        return Math.min(div, 16);
    }

    // ---- Shared static entry points for ClientTickSlicerMixin ----

    public static long beginSharedTick(Object level) {
        return SHARED.beginTick(level);
    }

    public static boolean shouldSkipShared(
            int entityId, double distSq, boolean occluded, boolean exempt, long tickCount) {
        return SHARED.shouldSkipTick(entityId, distSq, occluded, exempt, tickCount);
    }

    public static boolean consumeSharedWasSkipped(int entityId) {
        return SHARED.consumeWasSkipped(entityId);
    }

    public static void clearShared() {
        SHARED.clear();
    }

    public static boolean isBeyondThreshold(double distSq) {
        return distSq >= SHARED.distSqThreshold;
    }

    // ---- Core instance API (unit-testable without MC bootstrap) ----

    public long beginTick(Object level) {
        if (this.activeLevel != level) {
            clear();
            this.activeLevel = level;
        }
        return ++this.tickCounter;
    }

    public boolean shouldSkipTick(
            int entityId, double distSq, boolean occluded, boolean exempt, long tickCount) {
        if (!this.enabled || this.divisor <= 1 || exempt) {
            return false;
        }
        if (distSq < this.distSqThreshold && !occluded) {
            return false;
        }
        int phase = (entityId & 0x7FFFFFFF);
        boolean skip = ((tickCount + phase) % this.divisor) != 0L;
        if (skip) {
            markSkipped(entityId);
        }
        return skip;
    }

    public boolean consumeWasSkipped(int entityId) {
        if (this.skippedSize == 0 || isSentinel(entityId)) {
            return false;
        }
        int[] table = this.skippedTable;
        int mask = table.length - 1;
        int idx = mix(entityId) & mask;
        while (true) {
            int cur = table[idx];
            if (cur == EMPTY) {
                return false;
            }
            if (cur == entityId) {
                table[idx] = TOMBSTONE;
                this.skippedSize--;
                this.tombstones++;
                return true;
            }
            idx = (idx + 1) & mask;
        }
    }

    public void clear() {
        if (this.skippedSize > 0 || this.tombstones > 0) {
            Arrays.fill(this.skippedTable, EMPTY);
            this.skippedSize = 0;
            this.tombstones = 0;
        }
        this.activeLevel = null;
        this.tickCounter = 0L;
    }

    public double distSqThreshold() {
        return this.distSqThreshold;
    }

    public int divisor() {
        return this.divisor;
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public int skippedCount() {
        return this.skippedSize;
    }

    private void markSkipped(int entityId) {
        if (isSentinel(entityId)) {
            return;
        }
        if ((this.skippedSize + this.tombstones + 1) * 4 >= this.skippedTable.length * 3) {
            rehash(this.skippedSize * 2 >= this.skippedTable.length
                ? this.skippedTable.length << 1
                : this.skippedTable.length);
        }
        int[] table = this.skippedTable;
        int mask = table.length - 1;
        int idx = mix(entityId) & mask;
        int firstTombstone = -1;
        while (true) {
            int cur = table[idx];
            if (cur == entityId) {
                return;
            }
            if (cur == EMPTY) {
                int dst = firstTombstone >= 0 ? firstTombstone : idx;
                if (firstTombstone >= 0) {
                    this.tombstones--;
                }
                table[dst] = entityId;
                this.skippedSize++;
                return;
            }
            if (cur == TOMBSTONE && firstTombstone < 0) {
                firstTombstone = idx;
            }
            idx = (idx + 1) & mask;
        }
    }

    private void rehash(int newCap) {
        int[] old = this.skippedTable;
        int[] next = new int[newCap];
        Arrays.fill(next, EMPTY);
        int mask = newCap - 1;
        for (int i = 0; i < old.length; i++) {
            int v = old[i];
            if (v == EMPTY || v == TOMBSTONE) {
                continue;
            }
            int idx = mix(v) & mask;
            while (next[idx] != EMPTY) {
                idx = (idx + 1) & mask;
            }
            next[idx] = v;
        }
        this.skippedTable = next;
        this.tombstones = 0;
    }

    private static boolean isSentinel(int id) {
        return id == EMPTY || id == TOMBSTONE;
    }

    private static int mix(int x) {
        x ^= x >>> 16;
        x *= 0x7FEB352D;
        x ^= x >>> 15;
        x *= 0x846CA68B;
        x ^= x >>> 16;
        return x;
    }
}
