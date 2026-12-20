package com.xgdt.dx12.dx12;

import com.xgdt.dx12.config.Dx12Config;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Lightweight HUD overlay displaying average FPS, 1% low, and 0.1% low.
 *
 * <p>Uses a fixed-size circular frame-time buffer with zero per-frame allocations
 * and refreshes the sorted percentile readout at 4 Hz (every 250 ms).
 */
public final class Dx12FpsOverlay {
    private static final int CAPACITY = 32768;
    private static final long FPS_WINDOW_NS = 1_000_000_000L;
    private static final long LOW_WINDOW_NS = 10_000_000_000L;
    private static final long MAX_SAMPLE_NS = 2_000_000_000L;
    private static final long UPDATE_INTERVAL_NS = 250_000_000L;

    private static final int BG_COLOR = 0x900A0E14;
    private static final int LABEL_COLOR = 0xFF9AA4AF;
    private static final int COLOR_GOOD = 0xFF8BE28F;
    private static final int COLOR_WARN = 0xFFFFC86B;
    private static final int COLOR_BAD = 0xFFFF7A7A;
    private static final int COLOR_UNKNOWN = 0xFFD0D7DE;

    private static final String LBL_FPS = "FPS ";
    private static final String LBL_LOW_1 = "  1% Low ";
    private static final String LBL_LOW_01 = "  0.1% Low ";

    private static final int TOP_K = Math.max(1, (int) Math.round(CAPACITY * 0.01));
    private static final long[] frameTimesNs = new long[CAPACITY];
    private static final long[] topSlowest = new long[TOP_K];
    private static int writeIndex;
    private static int sampleCount;

    private static boolean configSynced;
    public static volatile boolean enabled = true;

    private static long lastUpdateNs;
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
    private static int cachedBgWidth;
    private static int cachedOffValFps;
    private static int cachedOffLblLow1;
    private static int cachedOffValLow1;
    private static int cachedOffLblLow01;
    private static int cachedOffValLow01;

    private Dx12FpsOverlay() {}

    /** Records one frame interval (nanoseconds) from the render thread. */
    public static void recordFrame(long dtNs, long nowNs) {
        if (dtNs <= 0L || dtNs > MAX_SAMPLE_NS) {
            return;
        }
        frameTimesNs[writeIndex] = dtNs;
        writeIndex = (writeIndex + 1) % CAPACITY;
        if (sampleCount < CAPACITY) {
            sampleCount++;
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
        long now = System.nanoTime();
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
        int available = sampleCount;
        if (available <= 0) {
            fpsText = "--";
            low1Text = "--";
            low01Text = "--";
            fpsColor = COLOR_UNKNOWN;
            low1Color = COLOR_UNKNOWN;
            low01Color = COLOR_UNKNOWN;
        } else {
            long fpsSumNs = 0L;
            int fpsFrames = 0;
            long lowSumNs = 0L;
            int lowFrames = 0;

            int topCount = 0;
            int idx = writeIndex;
            for (int i = 0; i < available; i++) {
                idx = (idx - 1 + CAPACITY) % CAPACITY;
                long dt = frameTimesNs[idx];
                if (fpsSumNs < FPS_WINDOW_NS) {
                    fpsSumNs += dt;
                    fpsFrames++;
                }
                if (lowSumNs < LOW_WINDOW_NS) {
                    lowSumNs += dt;
                    lowFrames++;
                    if (topCount < TOP_K || dt > topSlowest[TOP_K - 1]) {
                        int pos = topCount < TOP_K ? topCount++ : TOP_K - 1;
                        while (pos > 0 && topSlowest[pos - 1] < dt) {
                            topSlowest[pos] = topSlowest[pos - 1];
                            pos--;
                        }
                        topSlowest[pos] = dt;
                    }
                } else {
                    break;
                }
            }

            if (fpsFrames > 0 && fpsSumNs > 0L) {
                int fps = Math.max(0, (int) Math.round(fpsFrames * 1_000_000_000.0 / fpsSumNs));
                fpsText = Integer.toString(fps);
                fpsColor = colorForFps(fps);
            } else {
                fpsText = "--";
                fpsColor = COLOR_UNKNOWN;
            }

            if (lowFrames > 0) {
                int low1 = averageSlowestFps(lowFrames, topCount, 0.01);
                int low01 = averageSlowestFps(lowFrames, topCount, 0.001);
                low1Text = Integer.toString(low1);
                low01Text = Integer.toString(low01);
                low1Color = colorForFps(low1);
                low01Color = colorForFps(low01);
            } else {
                low1Text = "--";
                low01Text = "--";
                low1Color = COLOR_UNKNOWN;
                low01Color = COLOR_UNKNOWN;
            }
        }

        if (cachedFontRef != font) {
            cachedFontRef = font;
            cachedLblFpsW = font.width(LBL_FPS);
            cachedLblLow1W = font.width(LBL_LOW_1);
            cachedLblLow01W = font.width(LBL_LOW_01);
        }

        int off = cachedLblFpsW;
        cachedOffValFps = off;
        off += font.width(fpsText);
        cachedOffLblLow1 = off;
        off += cachedLblLow1W;
        cachedOffValLow1 = off;
        off += font.width(low1Text);
        cachedOffLblLow01 = off;
        off += cachedLblLow01W;
        cachedOffValLow01 = off;
        off += font.width(low01Text);
        cachedBgWidth = off + 10;
    }

    private static int averageSlowestFps(int totalCount, int availableTop, double fraction) {
        int worstCount = Math.max(1, (int) Math.round(totalCount * fraction));
        if (worstCount > availableTop) {
            worstCount = availableTop;
        }
        long worstSumNs = 0L;
        for (int i = 0; i < worstCount; i++) {
            worstSumNs += topSlowest[i];
        }
        if (worstSumNs <= 0L) {
            return 0;
        }
        return Math.max(0, (int) Math.round(worstCount * 1_000_000_000.0 / worstSumNs));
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
