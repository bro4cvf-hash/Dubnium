package com.xgdt.dx12.gui;

import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * 玻璃拟态 UI 的基础矢量绘制原语：图标按钮、圆盘、月牙与抗锯齿圆角渐变矩形。
 */
final class GlassUiDraw {
    private GlassUiDraw() {
    }

    static void drawThemeButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                boolean hovered) {
        roundedRect(graphics, x, y, size, size, size / 2,
            Dx12GlassUi.onSurface(hovered ? 0.16f : 0.06f));
        int cx = x + size / 2;
        int cy = y + size / 2;
        int r = size / 4;
        if (Dx12GlassUi.isDark()) {
            // 当前深色：显示太阳（点击切到浅色）。
            drawDisc(graphics, cx, cy, r, Dx12GlassUi.text());
            for (int i = 0; i < 4; i++) {
                int dx = i == 0 ? 1 : i == 1 ? -1 : 0;
                int dy = i == 2 ? 1 : i == 3 ? -1 : 0;
                int sx = cx + dx * (r + 2);
                int sy = cy + dy * (r + 2);
                graphics.fill(sx + Math.min(dx, 0), sy + Math.min(dy, 0),
                    sx + Math.max(dx, 0) + 1, sy + Math.max(dy, 0) + 1, Dx12GlassUi.text());
            }
        } else {
            // 当前浅色：显示月牙（点击切到深色）。
            drawCrescent(graphics, cx, cy, r + 1, Dx12GlassUi.text());
        }
    }

    static void drawAccentButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                 boolean hovered) {
        roundedRect(graphics, x, y, size, size, size / 2,
            Dx12GlassUi.onSurface(hovered ? 0.16f : 0.06f));
        int cx = x + size / 2;
        int cy = y + size / 2;
        int r = (size - 14) / 2;
        if (hovered) {
            drawDisc(graphics, cx, cy, r + 2, Dx12GlassUi.alphaMul(Dx12GlassUi.accent(), 0.35f));
        }
        drawDisc(graphics, cx, cy, r, Dx12GlassUi.accent());
    }

    /** 像素圆盘（行扫描）。 */
    static void drawDisc(GuiGraphicsExtractor graphics, int cx, int cy, int radius, int color) {
        for (int dy = -radius; dy <= radius; dy++) {
            float half = (float) Math.sqrt(Math.max(0f, (float) radius * radius - (float) dy * dy));
            int left = cx - (int) half;
            int right = cx + (int) half + 1;
            if (right > left) {
                graphics.fill(left, cy + dy, right, cy + dy + 1, color);
            }
        }
    }

    /** 月牙：圆盘挖去右上偏移的圆（行扫描分段填充，无需擦除）。 */
    private static void drawCrescent(GuiGraphicsExtractor graphics, int cx, int cy, int radius,
                                     int color) {
        int offsetX = Math.round(radius * 0.55f);
        int offsetY = Math.round(radius * 0.4f);
        float carve = radius * 0.92f;
        for (int dy = -radius; dy <= radius; dy++) {
            float half = (float) Math.sqrt(Math.max(0f, (float) radius * radius - (float) dy * dy));
            int left = cx - (int) half;
            int right = cx + (int) half + 1;
            float carveDy = dy + offsetY;
            if (Math.abs(carveDy) < carve) {
                float halfCarve = (float) Math.sqrt(carve * carve - carveDy * carveDy);
                int carveLeft = cx + offsetX - (int) halfCarve;
                int carveRight = cx + offsetX + (int) halfCarve;
                if (carveLeft > left) {
                    graphics.fill(left, cy + dy, Math.min(carveLeft, right), cy + dy + 1, color);
                }
                if (carveRight < right) {
                    graphics.fill(Math.max(carveRight, left), cy + dy, right, cy + dy + 1, color);
                }
            } else {
                graphics.fill(left, cy + dy, right, cy + dy + 1, color);
            }
        }
    }

    static void roundedRect(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                            int radius, int color) {
        roundedGradient(graphics, x, y, w, h, radius, color, color);
    }

    /**
     * 行扫描绘制抗锯齿大圆角矩形（可选纵向渐变）。
     * 每行按圆弧内缩，边缘不足 1px 的列用低 alpha 叠画羽化，避免像素锯齿。
     */
    static void roundedGradient(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                int radius, int topColor, int bottomColor) {
        if (w <= 0 || h <= 0) {
            return;
        }
        int r = Math.min(radius, Math.min(w / 2, h / 2));
        if (r <= 0) {
            if (topColor == bottomColor) {
                graphics.fill(x, y, x + w, y + h, topColor);
            } else {
                graphics.fillGradient(x, y, x + w, y + h, topColor, bottomColor);
            }
            return;
        }

        boolean solid = topColor == bottomColor;
        float invH = h > 1 ? 1f / (h - 1) : 0f;
        float rSq = (float) r * r;

        emitRoundedCap(graphics, x, y, w, h, r, rSq, 0, r, true, topColor, bottomColor, solid, invH);

        int midStart = r;
        int midEnd = h - r;
        if (midEnd > midStart) {
            if (solid) {
                graphics.fill(x, y + midStart, x + w, y + midEnd, topColor);
            } else {
                int midTopColor = Dx12GlassUi.lerpColor(topColor, bottomColor, midStart * invH);
                int midBotColor = Dx12GlassUi.lerpColor(topColor, bottomColor, (midEnd - 1) * invH);
                graphics.fillGradient(x, y + midStart, x + w, y + midEnd, midTopColor, midBotColor);
            }
        }

        int botStart = Math.max(r, h - r);
        emitRoundedCap(graphics, x, y, w, h, r, rSq, botStart, h, false, topColor, bottomColor, solid, invH);
    }

    private static void emitRoundedCap(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                       int r, float rSq, int startRow, int endRow, boolean top,
                                       int topColor, int bottomColor, boolean solid, float invH) {
        int runLeft = 0;
        int runRight = 0;
        int runStart = -1;
        int runEnd = -1;
        for (int row = startRow; row < endRow; row++) {
            float dy = top ? (r - (row + 0.5f)) : ((row + 0.5f) - (h - r));
            float inset = r - (float) Math.sqrt(Math.max(0f, rSq - dy * dy));
            int ix = (int) Math.floor(inset);
            float frac = inset - ix;
            int left = x + ix;
            int right = x + w - ix;
            if (right <= left) {
                continue;
            }
            int color = solid ? topColor : Dx12GlassUi.lerpColor(topColor, bottomColor, row * invH);
            if (frac > 0.02f) {
                int edgeColor = Dx12GlassUi.alphaMul(color, 1f - frac);
                graphics.fill(left, y + row, left + 1, y + row + 1, edgeColor);
                graphics.fill(right - 1, y + row, right, y + row + 1, edgeColor);
                left += 1;
                right -= 1;
            }
            if (right > left) {
                if (solid) {
                    if (runStart >= 0 && runEnd == row && runLeft == left && runRight == right) {
                        runEnd = row + 1;
                    } else {
                        if (runStart >= 0) {
                            graphics.fill(runLeft, y + runStart, runRight, y + runEnd, topColor);
                        }
                        runLeft = left;
                        runRight = right;
                        runStart = row;
                        runEnd = row + 1;
                    }
                } else {
                    graphics.fill(left, y + row, right, y + row + 1, color);
                }
            }
        }
        if (runStart >= 0) {
            graphics.fill(runLeft, y + runStart, runRight, y + runEnd, topColor);
        }
    }
}
