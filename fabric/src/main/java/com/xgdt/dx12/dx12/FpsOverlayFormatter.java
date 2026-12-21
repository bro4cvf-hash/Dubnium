package com.xgdt.dx12.dx12;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

/**
 * Percentile calculation, color coding, and cached text layout for {@link Dx12FpsOverlay}.
 */
final class FpsOverlayFormatter {
    static final int BG_COLOR = 0x900A0E14;
    static final int LABEL_COLOR = 0xFF9AA4AF;
    static final int COLOR_GOOD = 0xFF8BE28F;
    static final int COLOR_WARN = 0xFFFFC86B;
    static final int COLOR_BAD = 0xFFFF7A7A;
    static final int COLOR_UNKNOWN = 0xFFD0D7DE;

    private static final String LBL_FPS = "FPS ";
    private static final String LBL_LOW_1 = "  1% Low ";
    private static final String LBL_LOW_01 = "  0.1% Low ";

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
    private static FormattedCharSequence cachedLine = FormattedCharSequence.EMPTY;
    private static int cachedBgWidth;

    private FpsOverlayFormatter() {}

    static FormattedCharSequence cachedLine() {
        return cachedLine;
    }

    static int cachedBgWidth() {
        return cachedBgWidth;
    }

    static int[] computeMetrics(int available, int fCount, long fSum,
                                int[] bucketCount, long[] bucketSumNs, int bucketLen) {
        int fps = -1;
        int low1 = -1;
        int low01 = -1;

        if (available > 0) {
            if (fCount > 0 && fSum > 0L) {
                fps = Math.max(0, (int) Math.round(fCount * 1_000_000_000.0 / fSum));
            }

            int worst1 = Math.max(1, (int) Math.round(available * 0.01));
            int worst01 = Math.max(1, (int) Math.round(available * 0.001));
            int rem1 = worst1;
            int rem01 = worst01;
            long sum1 = 0L;
            long sum01 = 0L;

            for (int b = bucketLen - 1; b >= 0; b--) {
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

        return new int[]{fps, low1, low01};
    }

    static void updateLayout(Font font, int fps, int low1, int low01) {
        boolean fontChanged = (cachedFontRef != font);
        if (fontChanged) {
            cachedFontRef = font;
        }

        boolean textDirty = fontChanged || cachedBgWidth == 0;
        if (fps != lastFps) {
            lastFps = fps;
            fpsText = fps < 0 ? "--" : Integer.toString(fps);
            fpsColor = fps < 0 ? COLOR_UNKNOWN : colorForFps(fps);
            textDirty = true;
        }

        if (low1 != lastLow1) {
            lastLow1 = low1;
            low1Text = low1 < 0 ? "--" : Integer.toString(low1);
            low1Color = low1 < 0 ? COLOR_UNKNOWN : colorForFps(low1);
            textDirty = true;
        }

        if (low01 != lastLow01) {
            lastLow01 = low01;
            low01Text = low01 < 0 ? "--" : Integer.toString(low01);
            low01Color = low01 < 0 ? COLOR_UNKNOWN : colorForFps(low01);
            textDirty = true;
        }

        if (textDirty) {
            int lblRgb = LABEL_COLOR & 0xFFFFFF;
            cachedLine = Component.empty()
                .append(Component.literal(LBL_FPS).withColor(lblRgb))
                .append(Component.literal(fpsText).withColor(fpsColor & 0xFFFFFF))
                .append(Component.literal(LBL_LOW_1).withColor(lblRgb))
                .append(Component.literal(low1Text).withColor(low1Color & 0xFFFFFF))
                .append(Component.literal(LBL_LOW_01).withColor(lblRgb))
                .append(Component.literal(low01Text).withColor(low01Color & 0xFFFFFF))
                .getVisualOrderText();
            cachedBgWidth = font.width(cachedLine) + 10;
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
