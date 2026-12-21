package com.xgdt.dx12.dx12;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Lightweight HUD overlay displaying average FPS, 1% low, and 0.1% low.
 *
 * <p>Uses a fixed-size circular frame-time ring paired with an O(1) log-scale
 * histogram (740 buckets spanning 0..2000 ms) for zero per-frame allocations
 * and sub-microsecond 4 Hz percentile updates.
 */
public final class Dx12FpsOverlay {
    private static final int CAPACITY = 32768;
    private static final int CAPACITY_MASK = CAPACITY - 1;
    private static final long FPS_WINDOW_NS = 1_000_000_000L;
    private static final long LOW_WINDOW_NS = 10_000_000_000L;
    private static final long MAX_SAMPLE_NS = 2_000_000_000L;
    private static final long UPDATE_INTERVAL_NS = 250_000_000L;

    // 740 fixed buckets:
    //   [0..199]   : 0..2 ms at 10 us resolution (200 buckets)
    //   [200..379] : 2..20 ms at 100 us resolution (180 buckets)
    //   [380..559] : 20..200 ms at 1 ms resolution (180 buckets)
    //   [560..739] : 200..2000 ms at 10 ms resolution (180 buckets)
    private static final int BUCKET_COUNT = 740;
    private static final long[] ringDtNs = new long[CAPACITY];
    private static final short[] ringBucket = new short[CAPACITY];
    private static final long[] bucketSumNs = new long[BUCKET_COUNT];
    private static final int[] bucketCount = new int[BUCKET_COUNT];

    private static int head;
    private static int tail;
    private static int sampleCount;
    private static long windowSumNs;

    private static int fpsTail;
    private static int fpsCount;
    private static long fpsSumNs;

    private static volatile long lastRecordedNowNs;

    private static boolean configSynced;
    public static volatile boolean enabled = true;

    private static long lastUpdateNs;

    private Dx12FpsOverlay() {}

    private static int bucketForNs(long dtNs) {
        if (dtNs < 2_000_000L) {
            return (int) (dtNs / 10_000L);
        }
        if (dtNs < 20_000_000L) {
            return 200 + (int) ((dtNs - 2_000_000L) / 100_000L);
        }
        if (dtNs < 200_000_000L) {
            return 380 + (int) ((dtNs - 20_000_000L) / 1_000_000L);
        }
        int b = 560 + (int) ((dtNs - 200_000_000L) / 10_000_000L);
        return b >= BUCKET_COUNT ? BUCKET_COUNT - 1 : b;
    }

    /** Records one frame interval (nanoseconds) from the render thread in amortized O(1). */
    public static void recordFrame(long dtNs, long nowNs) {
        if (dtNs <= 0L || dtNs > MAX_SAMPLE_NS) {
            return;
        }
        lastRecordedNowNs = nowNs;

        if (sampleCount == CAPACITY) {
            evictOldest();
        }

        int b = bucketForNs(dtNs);
        ringDtNs[head] = dtNs;
        ringBucket[head] = (short) b;
        head = (head + 1) & CAPACITY_MASK;
        sampleCount++;
        windowSumNs += dtNs;
        bucketCount[b]++;
        bucketSumNs[b] += dtNs;

        fpsSumNs += dtNs;
        fpsCount++;

        while (sampleCount > 1 && windowSumNs > LOW_WINDOW_NS) {
            long oldDt = ringDtNs[tail];
            if (windowSumNs - oldDt < LOW_WINDOW_NS) {
                break;
            }
            evictOldest();
        }

        while (fpsCount > 1 && fpsSumNs > FPS_WINDOW_NS) {
            long oldDt = ringDtNs[fpsTail];
            if (fpsSumNs - oldDt < FPS_WINDOW_NS) {
                break;
            }
            fpsSumNs -= oldDt;
            fpsTail = (fpsTail + 1) & CAPACITY_MASK;
            fpsCount--;
        }
    }

    private static void evictOldest() {
        long oldDt = ringDtNs[tail];
        int oldB = ringBucket[tail] & 0xFFFF;
        bucketCount[oldB]--;
        bucketSumNs[oldB] -= oldDt;
        windowSumNs -= oldDt;
        tail = (tail + 1) & CAPACITY_MASK;
        sampleCount--;
        if (fpsCount > sampleCount) {
            fpsSumNs -= oldDt;
            fpsTail = (fpsTail + 1) & CAPACITY_MASK;
            fpsCount--;
        }
    }

    /** Renders the FPS / 1% Low / 0.1% Low overlay in the top-left corner when enabled. */
    public static void render(Minecraft minecraft, GuiGraphicsExtractor graphics) {
        if (!configSynced) {
            configSynced = true;
            enabled = Dx12Config.getInstance().isShowFps();
        }
        if (!enabled) {
            return;
        }
        if (!minecraft.isGameLoadFinished()
            || (minecraft.gui.hud.isHidden() && minecraft.gui.screen() == null)
            || minecraft.debugEntries.isOverlayVisible()) {
            return;
        }

        Font font = minecraft.font;
        long cachedNow = lastRecordedNowNs;
        long now = cachedNow > 0L ? cachedNow : System.nanoTime();
        if (lastUpdateNs == 0L || now - lastUpdateNs >= UPDATE_INTERVAL_NS
            || FpsOverlayFormatter.cachedBgWidth() == 0) {
            lastUpdateNs = now;
            int[] m = FpsOverlayFormatter.computeMetrics(
                sampleCount, fpsCount, fpsSumNs, bucketCount, bucketSumNs, BUCKET_COUNT);
            FpsOverlayFormatter.updateLayout(font, m[0], m[1], m[2]);
        }

        if (minecraft.gui.screen() != null) {
            graphics.nextStratum();
        }

        int x = 6;
        int y = 6;
        int padX = 5;
        int padY = 3;
        int bgH = font.lineHeight + padY * 2;
        graphics.fill(x, y, x + FpsOverlayFormatter.cachedBgWidth(), y + bgH,
            FpsOverlayFormatter.BG_COLOR);

        int tx = x + padX;
        int ty = y + padY;
        graphics.text(font, FpsOverlayFormatter.cachedLine(), tx, ty,
            FpsOverlayFormatter.COLOR_UNKNOWN, true);
    }

    /** Returns a snapshot map of avg FPS, 1% low, 0.1% low, and sample counts. */
    public static java.util.Map<String, Object> snapshotMap() {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        int available = sampleCount;
        int fCount = fpsCount;
        long fSum = fpsSumNs;
        int[] m = FpsOverlayFormatter.computeMetrics(
            available, fCount, fSum, bucketCount, bucketSumNs, BUCKET_COUNT);
        out.put("enabled", enabled);
        out.put("avg", m[0] >= 0 ? m[0] : 0);
        out.put("low1", m[1] >= 0 ? m[1] : 0);
        out.put("low01", m[2] >= 0 ? m[2] : 0);
        out.put("samples", available);
        out.put("fpsSamples", fCount);
        return out;
    }
}
