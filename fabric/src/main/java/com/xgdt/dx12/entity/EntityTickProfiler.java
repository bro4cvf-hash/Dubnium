package com.xgdt.dx12.entity;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.function.Consumer;

/**
 * Opt-in per-class profiler for {@code ClientLevel.tickNonPassenger(Entity)}.
 *
 * <p>Gated by {@code -Ddx12.entProf=true} (default {@code false}). When disabled,
 * all static entry points short-circuit on the {@code static final boolean ENABLED}
 * constant so the JIT compiles them out with zero runtime and zero allocation overhead.
 *
 * <p>When enabled, tracks cumulative nanoseconds and call count per concrete
 * {@code entity.getClass()} (zero allocation after each class is seen once) and logs
 * the top-5 slowest classes every 200 ticks or &gt;= 2 seconds, whichever comes first.
 */
public final class EntityTickProfiler {

    public static final boolean ENABLED = Boolean.getBoolean("dx12.entProf");
    public static final int DEFAULT_TOP_K = 5;
    public static final int DEFAULT_LOG_INTERVAL_TICKS = 200;
    public static final long DEFAULT_LOG_INTERVAL_NS = 2_000_000_000L;

    private static final EntityTickProfiler SHARED = new EntityTickProfiler(
            ENABLED,
            DEFAULT_LOG_INTERVAL_TICKS,
            DEFAULT_LOG_INTERVAL_NS,
            System.out::println);

    public record Entry(Class<?> entityClass, long totalNs, int count) {}

    private static final class Stat {
        final Class<?> entityClass;
        long totalNs;
        int count;
        Stat(Class<?> entityClass) { this.entityClass = entityClass; }
    }

    private final boolean enabled;
    private final int logIntervalTicks;
    private final long logIntervalNs;
    private final Consumer<String> logger;
    private final IdentityHashMap<Class<?>, Stat> stats = new IdentityHashMap<>(64);
    private final Stat[] topBuf = new Stat[DEFAULT_TOP_K];
    private long ticksSinceLog, lastLogNs, totalNs;
    private int totalCalls;

    public EntityTickProfiler(boolean enabled, int logIntervalTicks, long logIntervalNs, Consumer<String> logger) {
        this.enabled = enabled;
        this.logIntervalTicks = Math.max(1, logIntervalTicks);
        this.logIntervalNs = Math.max(1L, logIntervalNs);
        this.logger = logger != null ? logger : System.out::println;
    }

    public static void recordShared(Class<?> entityClass, long elapsedNs) {
        if (ENABLED) SHARED.record(entityClass, elapsedNs);
    }

    public static void onSharedTickEnd() {
        if (ENABLED) SHARED.onTickEnd(System.nanoTime());
    }

    public void record(Class<?> entityClass, long elapsedNs) {
        if (!this.enabled || entityClass == null || elapsedNs < 0L) {
            return;
        }
        Stat stat = this.stats.get(entityClass);
        if (stat == null) {
            stat = new Stat(entityClass);
            this.stats.put(entityClass, stat);
        }
        stat.totalNs += elapsedNs;
        stat.count++;
        this.totalNs += elapsedNs;
        this.totalCalls++;
    }

    public void onTickEnd(long nowNs) {
        if (!this.enabled) {
            return;
        }
        if (this.lastLogNs == 0L) {
            this.lastLogNs = nowNs;
        }
        this.ticksSinceLog++;
        boolean tickDue = this.ticksSinceLog >= this.logIntervalTicks;
        boolean timeDue = (nowNs - this.lastLogNs) >= this.logIntervalNs;
        if (!tickDue && !timeDue) {
            return;
        }
        if (this.totalCalls > 0) {
            int found = selectTop(this.topBuf);
            this.logger.accept(formatReport(found));
        }
        resetStats();
        this.lastLogNs = nowNs;
    }

    public List<Entry> topEntries(int maxCount) {
        if (maxCount <= 0 || this.stats.isEmpty()) {
            return List.of();
        }
        int cap = Math.min(maxCount, this.stats.size());
        Stat[] buf = cap <= this.topBuf.length ? this.topBuf : new Stat[cap];
        int found = selectTop(buf);
        List<Entry> out = new ArrayList<>(found);
        for (int i = 0; i < found; i++) {
            Stat s = buf[i];
            out.add(new Entry(s.entityClass, s.totalNs, s.count));
            buf[i] = null;
        }
        return out;
    }

    public void reset() {
        resetStats();
        this.lastLogNs = 0L;
    }

    public boolean isEnabled() {
        return this.enabled;
    }

    public int totalCalls() {
        return this.totalCalls;
    }

    public long totalNs() {
        return this.totalNs;
    }

    public int classCount() {
        return this.stats.size();
    }

    public long ticksSinceLog() {
        return this.ticksSinceLog;
    }

    private int selectTop(Stat[] out) {
        Arrays.fill(out, null);
        int k = out.length;
        int filled = 0;
        for (Stat s : this.stats.values()) {
            if (filled < k) {
                int pos = filled++;
                while (pos > 0 && out[pos - 1].totalNs < s.totalNs) {
                    out[pos] = out[pos - 1];
                    pos--;
                }
                out[pos] = s;
            } else if (s.totalNs > out[k - 1].totalNs) {
                int pos = k - 1;
                while (pos > 0 && out[pos - 1].totalNs < s.totalNs) {
                    out[pos] = out[pos - 1];
                    pos--;
                }
                out[pos] = s;
            }
        }
        return filled;
    }

    private String formatReport(int found) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("[dx12-ent-prof] top").append(found)
          .append(" over ").append(this.ticksSinceLog)
          .append(" ticks (total ").append(formatMs(this.totalNs))
          .append(" ms, ").append(this.totalCalls).append(" calls):");
        for (int i = 0; i < found; i++) {
            Stat s = this.topBuf[i];
            sb.append(i == 0 ? " " : ", ")
              .append(s.entityClass.getSimpleName())
              .append('=').append(formatMs(s.totalNs)).append("ms(").append(s.count).append(')');
            this.topBuf[i] = null;
        }
        return sb.toString();
    }

    private void resetStats() {
        this.stats.clear();
        this.ticksSinceLog = 0L;
        this.totalNs = 0L;
        this.totalCalls = 0;
    }

    private static String formatMs(long ns) {
        long hundredths = (ns + 5_000L) / 10_000L;
        long whole = hundredths / 100L;
        long frac = hundredths % 100L;
        return whole + (frac < 10L ? ".0" : ".") + frac;
    }
}
