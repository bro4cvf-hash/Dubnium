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

    private static final int BG_COLOR = 0x900A0E14;
    private static final int LABEL_COLOR = 0xFF9AA4AF;
    private static final int COLOR_GOOD = 0xFF8BE28F;
    private static final int COLOR_WARN = 0xFFFFC86B;
    private static final int COLOR_BAD = 0xFFFF7A7A;
    private static final int COLOR_UNKNOWN = 0xFFD0D7DE;

    private static final String LBL_FPS = "FPS ";
    private static final String LBL_LOW_1 = "  1% Low ";
    private static final String LBL_LOW_01 = "  0.1% Low ";

    private static boolean configSynced;
    public static volatile boolean enabled = true;

    private static long lastUpdateNs;
    private static int lastFps = -1;
    private static int lastLow1 = -1;
    private static int lastLow01 = -1;
    private static String fpsText = "--";
    private static String low1Text = "--";
    private static String low01Text = "--";
    private static int fpsColor = COLOR_UNKNOWN;
    private static int low1Color = COLOR_UNKNOWN;
    private static int low01Color = COLOR_UNKNOWN;

    private static Font cachedFontRef;
    private static int cachedLblFpsW;
    private static int cachedLblLow1W;
    private static int cachedLblLow01W;
    private static int cachedValFpsW;
    private static int cachedValLow1W;
    private static int cachedValLow01W;
    private static int cachedBgWidth;
    private static int cachedOffValFps;
    private static int cachedOffLblLow1;
    private static int cachedOffValLow1;
    private static int cachedOffLblLow01;
    private static int cachedOffValLow01;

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
        if (lastUpdateNs == 0L || now - lastUpdateNs >= UPDATE_INTERVAL_NS || cachedBgWidth == 0) {
            lastUpdateNs = now;
            recomputeAndLayout(font);
        }

        graphics.nextStratum();

        int x = 6;
        int y = 6;
        int padX = 5;
        int padY = 3;
        int bgH = font.lineHeight + padY * 2;
        graphics.fill(x, y, x + cachedBgWidth, y + bgH, BG_COLOR);

        int tx = x + padX;
        int ty = y + padY;
        graphics.text(font, LBL_FPS, tx, ty, LABEL_COLOR, true);
        graphics.text(font, fpsText, tx + cachedOffValFps, ty, fpsColor, true);
        graphics.text(font, LBL_LOW_1, tx + cachedOffLblLow1, ty, LABEL_COLOR, true);
        graphics.text(font, low1Text, tx + cachedOffValLow1, ty, low1Color, true);
        graphics.text(font, LBL_LOW_01, tx + cachedOffLblLow01, ty, LABEL_COLOR, true);
        graphics.text(font, low01Text, tx + cachedOffValLow01, ty, low01Color, true);
    }

    private static void recomputeAndLayout(Font font) {
        int fps = -1;
        int low1 = -1;
        int low01 = -1;

        int available = sampleCount;
        if (available > 0) {
            if (fpsCount > 0 && fpsSumNs > 0L) {
                fps = Math.max(0, (int) Math.round(fpsCount * 1_000_000_000.0 / fpsSumNs));
            }

            int worst1 = Math.max(1, (int) Math.round(available * 0.01));
            int worst01 = Math.max(1, (int) Math.round(available * 0.001));
            int rem1 = worst1;
            int rem01 = worst01;
            long sum1 = 0L;
            long sum01 = 0L;

            for (int b = BUCKET_COUNT - 1; b >= 0; b--) {
                int c = bucketCount[b];
                if (c == 0) {
                    continue;
                }
                long s = bucketSumNs[b];
                if (rem01 > 0) {
                    if (c <= rem01) {
                        sum01 += s;
                        rem01 -= c;
                    } else {
                        sum01 += (s * rem01) / c;
                        rem01 = 0;
                    }
                }
                if (rem1 > 0) {
                    if (c <= rem1) {
                        sum1 += s;
                        rem1 -= c;
                        if (rem1 == 0) {
                            break;
                        }
                    } else {
                        sum1 += (s * rem1) / c;
                        break;
                    }
                }
            }

            low1 = sum1 <= 0L ? 0 : Math.max(0, (int) Math.round(worst1 * 1_000_000_000.0 / sum1));
            low01 = sum01 <= 0L ? 0 : Math.max(0, (int) Math.round(worst01 * 1_000_000_000.0 / sum01));
        }

        boolean fontChanged = (cachedFontRef != font);
        if (fontChanged) {
            cachedFontRef = font;
            cachedLblFpsW = font.width(LBL_FPS);
            cachedLblLow1W = font.width(LBL_LOW_1);
            cachedLblLow01W = font.width(LBL_LOW_01);
        }

        boolean layoutDirty = fontChanged || cachedBgWidth == 0;
        if (fps != lastFps) {
            lastFps = fps;
            fpsText = fps < 0 ? "--" : Integer.toString(fps);
            fpsColor = fps < 0 ? COLOR_UNKNOWN : colorForFps(fps);
            cachedValFpsW = font.width(fpsText);
            layoutDirty = true;
        } else if (fontChanged) {
            cachedValFpsW = font.width(fpsText);
        }

        if (low1 != lastLow1) {
            lastLow1 = low1;
            low1Text = low1 < 0 ? "--" : Integer.toString(low1);
            low1Color = low1 < 0 ? COLOR_UNKNOWN : colorForFps(low1);
            cachedValLow1W = font.width(low1Text);
            layoutDirty = true;
        } else if (fontChanged) {
            cachedValLow1W = font.width(low1Text);
        }

        if (low01 != lastLow01) {
            lastLow01 = low01;
            low01Text = low01 < 0 ? "--" : Integer.toString(low01);
            low01Color = low01 < 0 ? COLOR_UNKNOWN : colorForFps(low01);
            cachedValLow01W = font.width(low01Text);
            layoutDirty = true;
        } else if (fontChanged) {
            cachedValLow01W = font.width(low01Text);
        }

        if (layoutDirty) {
            int off = cachedLblFpsW;
            cachedOffValFps = off;
            off += cachedValFpsW;
            cachedOffLblLow1 = off;
            off += cachedLblLow1W;
            cachedOffValLow1 = off;
            off += cachedValLow1W;
            cachedOffLblLow01 = off;
            off += cachedLblLow01W;
            cachedOffValLow01 = off;
            off += cachedValLow01W;
            cachedBgWidth = off + 10;
        }
    }

    private static int colorForFps(int fps) {
        if (fps >= 60) {
            return COLOR_GOOD;
        }
        if (fps >= 30) {
            return COLOR_WARN;
        }
        return COLOR_BAD;
    }
}
