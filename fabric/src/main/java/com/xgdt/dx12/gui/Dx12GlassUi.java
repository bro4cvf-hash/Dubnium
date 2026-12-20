package com.xgdt.dx12.gui;

import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;

/**
 * DX12 设置界面共用的玻璃拟态样式：深色 / 浅色主题、可切换强调色，
 * 以及圆角抗锯齿绘制与缓动动画原语。
 *
 * <p>主题与强调色是全局静态状态，两个设置界面即时同步。
 */
final class Dx12GlassUi {
    /** 设计基准尺寸：面板尽量保持这个大小，屏幕更小时才收缩。 */
    static final int DESIGN_WIDTH = 1787;
    static final int DESIGN_HEIGHT = 895;

    /** 缓动时长（150ms-300ms）。 */
    static final long ANIM_FAST = 160_000_000L;
    static final long ANIM_NORMAL = 220_000_000L;

    /** 可切换的强调色：青、绿、琥珀、紫、粉。 */
    private static final int[] ACCENTS = {
        0xFF7CD4FD, 0xFF8BE28F, 0xFFFFC86B, 0xFFC39BF7, 0xFFFF8FA8
    };

    private static boolean dark = true;
    private static int accentIndex = 0;

    private Dx12GlassUi() {
    }

    // ------------------------------------------------------------------
    // 主题 / 强调色
    // ------------------------------------------------------------------

    static boolean isDark() {
        return dark;
    }

    static void toggleTheme() {
        dark = !dark;
    }

    static int accent() {
        return ACCENTS[accentIndex];
    }

    static void cycleAccent() {
        accentIndex = (accentIndex + 1) % ACCENTS.length;
    }

    static int text() {
        return dark ? 0xFFFFFFFF : 0xFF1B2026;
    }

    static int textDim() {
        return dark ? 0xFF9AA4AF : 0xFF4E5963;
    }

    static int textMuted() {
        return dark ? 0xFF6C757E : 0xFF8C959E;
    }

    static int rowBg() {
        return dark ? 0x10FFFFFF : 0x0E000000;
    }

    static int rowBgHover() {
        return dark ? 0x1FFFFFFF : 0x1C000000;
    }

    static int panelTop() {
        return dark ? 0x5E10161D : 0x8CF7F9FC;
    }

    static int panelBottom() {
        return dark ? 0x8C090C11 : 0xC2E8ECF1;
    }

    static int navTop() {
        return dark ? 0x6611171F : 0x99F8FAFD;
    }

    static int navBottom() {
        return dark ? 0x990A0D12 : 0xD2E6EAEF;
    }

    static int shadow() {
        return dark ? 0x33000000 : 0x26000000;
    }

    static int fieldBg() {
        return dark ? 0x26FFFFFF : 0x14000000;
    }

    static int fieldBgFocus() {
        return dark ? 0x38FFFFFF : 0x26000000;
    }

    /** 当前主题下的"前景色"低透明度叠加（深色 → 白，浅色 → 黑）。 */
    static int onSurface(float alpha) {
        return alphaMul(dark ? 0xFFFFFFFF : 0xFF000000, alpha);
    }

    // ------------------------------------------------------------------
    // 图标按钮：主题切换（太阳 / 月亮）与强调色圆点
    // ------------------------------------------------------------------

    static void drawThemeButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                boolean hovered) {
        roundedRect(graphics, x, y, size, size, size / 2,
            onSurface(hovered ? 0.16f : 0.06f));
        int cx = x + size / 2;
        int cy = y + size / 2;
        int r = size / 4;
        if (dark) {
            // 当前深色：显示太阳（点击切到浅色）。
            drawDisc(graphics, cx, cy, r, text());
            for (int i = 0; i < 4; i++) {
                int dx = i == 0 ? 1 : i == 1 ? -1 : 0;
                int dy = i == 2 ? 1 : i == 3 ? -1 : 0;
                int sx = cx + dx * (r + 2);
                int sy = cy + dy * (r + 2);
                graphics.fill(sx + Math.min(dx, 0), sy + Math.min(dy, 0),
                    sx + Math.max(dx, 0) + 1, sy + Math.max(dy, 0) + 1, text());
            }
        } else {
            // 当前浅色：显示月牙（点击切到深色）。
            drawCrescent(graphics, cx, cy, r + 1, text());
        }
    }

    static void drawAccentButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                 boolean hovered) {
        roundedRect(graphics, x, y, size, size, size / 2,
            onSurface(hovered ? 0.16f : 0.06f));
        int cx = x + size / 2;
        int cy = y + size / 2;
        int r = (size - 14) / 2;
        if (hovered) {
            drawDisc(graphics, cx, cy, r + 2, alphaMul(accent(), 0.35f));
        }
        drawDisc(graphics, cx, cy, r, accent());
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

    // ------------------------------------------------------------------
    // 圆角 / 颜色 / 缓动 基础原语
    // ------------------------------------------------------------------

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
                int midTopColor = lerpColor(topColor, bottomColor, midStart * invH);
                int midBotColor = lerpColor(topColor, bottomColor, (midEnd - 1) * invH);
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
            int color = solid ? topColor : lerpColor(topColor, bottomColor, row * invH);
            if (frac > 0.02f) {
                int edgeColor = alphaMul(color, 1f - frac);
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

    static int alphaMul(int color, float factor) {
        int a = (int) (((color >>> 24) & 0xFF) * Mth.clamp(factor, 0f, 1f));
        return (a << 24) | (color & 0xFFFFFF);
    }

    static int lerpColor(int from, int to, float t) {
        float f = Mth.clamp(t, 0f, 1f);
        int a = (int) (((from >>> 24) & 0xFF) + (((to >>> 24) & 0xFF) - ((from >>> 24) & 0xFF)) * f);
        int r = (int) (((from >> 16) & 0xFF) + (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)) * f);
        int g = (int) (((from >> 8) & 0xFF) + (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)) * f);
        int b = (int) ((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * f);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    // ------------------------------------------------------------------
    // 性能影响评级 & 玻璃拟态 Tooltip
    // ------------------------------------------------------------------

    /** Sodium-Extra 风格的性能影响评级徽章：绿 / 黄 / 橙 / 红。 */
    enum ImpactLevel {
        LOW("低", "Low", 0xFF5CE67A, 0xFF1E7E34),
        MEDIUM("中", "Medium", 0xFFFFDF5C, 0xFF9C7200),
        HIGH("高", "High", 0xFFFF9A3D, 0xFFC75B12),
        VERY_HIGH("极高", "Very High", 0xFFFF6666, 0xFFB71C1C);

        private final String chineseLabel;
        private final String englishLabel;
        private final int darkColor;
        private final int lightColor;

        ImpactLevel(String chineseLabel, String englishLabel, int darkColor, int lightColor) {
            this.chineseLabel = chineseLabel;
            this.englishLabel = englishLabel;
            this.darkColor = darkColor;
            this.lightColor = lightColor;
        }

        String label(boolean chinese) {
            return chinese ? this.chineseLabel : this.englishLabel;
        }

        int color(boolean isDark) {
            return isDark ? this.darkColor : this.lightColor;
        }
    }

    /**
     * 绘制带柔和投影与可选性能影响徽章的玻璃拟态悬浮提示框，自动避开屏幕边缘。
     */
    static void drawTooltip(GuiGraphicsExtractor graphics, Font font, Component text,
                            ImpactLevel impact, boolean chinese,
                            int mouseX, int mouseY, int screenW, int screenH) {
        int maxTextW = Math.min(260, Math.max(120, screenW - 24));
        List<FormattedCharSequence> lines = font.split(text, maxTextW);
        if (lines.isEmpty() && impact == null) {
            return;
        }
        int padX = 10;
        int padY = 8;
        int lineGap = 2;
        int lineStep = font.lineHeight + lineGap;

        int boxTextW = 0;
        for (FormattedCharSequence line : lines) {
            boxTextW = Math.max(boxTextW, font.width(line));
        }

        String impactPrefix = null;
        String impactBadge = null;
        int badgeW = 0;
        int impactRowH = 0;
        if (impact != null) {
            impactPrefix = chinese ? "性能影响：" : "Impact: ";
            impactBadge = impact.label(chinese);
            badgeW = font.width(impactBadge) + 10;
            int impactW = font.width(impactPrefix) + badgeW;
            boxTextW = Math.max(boxTextW, impactW);
            impactRowH = (lines.isEmpty() ? 0 : 6) + Math.max(font.lineHeight, 12);
        }

        int boxW = boxTextW + padX * 2;
        int textBlockH = lines.isEmpty() ? 0 : lines.size() * lineStep - lineGap;
        int boxH = textBlockH + impactRowH + padY * 2;

        int x = mouseX + 12;
        int y = mouseY + 12;
        if (x + boxW + 6 > screenW) {
            x = mouseX - boxW - 10;
        }
        if (y + boxH + 6 > screenH) {
            y = mouseY - boxH - 10;
        }
        x = Mth.clamp(x, 6, Math.max(6, screenW - boxW - 6));
        y = Mth.clamp(y, 6, Math.max(6, screenH - boxH - 6));

        int bg = dark ? 0xE810151C : 0xF2F7F9FC;
        int border = dark ? 0x33FFFFFF : 0x24000000;
        int radius = 10;

        // 投影 + 外框微光 + 玻璃底色
        roundedRect(graphics, x - 1, y + 3, boxW + 2, boxH, radius + 2, shadow());
        roundedRect(graphics, x - 1, y - 1, boxW + 2, boxH + 2, radius + 1, border);
        roundedRect(graphics, x, y, boxW, boxH, radius, bg);

        int drawY = y + padY;
        int bodyColor = text();
        for (FormattedCharSequence line : lines) {
            graphics.text(font, line, x + padX, drawY, bodyColor);
            drawY += lineStep;
        }

        if (impact != null) {
            if (!lines.isEmpty()) {
                drawY += 4;
            }
            int badgeColor = impact.color(dark);
            int prefixX = x + padX;
            int prefixY = drawY + (12 - font.lineHeight) / 2 + 1;
            graphics.text(font, impactPrefix, prefixX, prefixY, textDim());

            int pillX = prefixX + font.width(impactPrefix);
            int pillY = drawY;
            int pillH = 12;
            roundedRect(graphics, pillX, pillY, badgeW, pillH, 6, alphaMul(badgeColor, dark ? 0.22f : 0.16f));
            graphics.text(font, impactBadge, pillX + 5, pillY + (pillH - font.lineHeight) / 2 + 1, badgeColor);
        }
    }

    static float easeOutCubic(float t) {
        float f = 1f - Mth.clamp(t, 0f, 1f);
        return 1f - f * f * f;
    }

    /** 150-300ms 缓动动画值（easeOutCubic），用于 Tab / 悬停 / 开关等交互。 */
    static final class Anim {
        private float value;
        private float target;
        private float from;
        private long startNanos;
        private long durationNanos;
        private boolean initialized;

        /** 设定目标并返回当前缓动值；目标不变时不会重置计时。 */
        float target(float newTarget, long duration) {
            this.durationNanos = Math.max(1L, duration);
            if (!this.initialized) {
                this.value = newTarget;
                this.from = newTarget;
                this.target = newTarget;
                this.initialized = true;
                return this.value;
            }
            if (Math.abs(newTarget - this.target) > 1e-4f) {
                this.from = this.value;
                this.target = newTarget;
                this.startNanos = System.nanoTime();
            }
            return this.value();
        }

        /** 立刻把当前值设为指定值（用于从 0 开始的入场动画）。 */
        void snap(float value) {
            this.value = value;
            this.from = value;
            this.target = value;
            this.startNanos = System.nanoTime();
            this.initialized = true;
        }

        float value() {
            if (!this.initialized) {
                return 0f;
            }
            long elapsed = System.nanoTime() - this.startNanos;
            if (elapsed >= this.durationNanos || this.from == this.target) {
                this.value = this.target;
                return this.value;
            }
            float t = (float) elapsed / this.durationNanos;
            this.value = this.from + (this.target - this.from) * easeOutCubic(t);
            return this.value;
        }
    }
}
