package com.xgdt.dx12.gui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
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
    // 绘制原语委托（保持原有调用签名不变）
    // ------------------------------------------------------------------

    static void drawThemeButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                boolean hovered) {
        GlassUiDraw.drawThemeButton(graphics, x, y, size, hovered);
    }

    static void drawAccentButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                 boolean hovered) {
        GlassUiDraw.drawAccentButton(graphics, x, y, size, hovered);
    }

    /** 像素圆盘（行扫描）。 */
    static void drawDisc(GuiGraphicsExtractor graphics, int cx, int cy, int radius, int color) {
        GlassUiDraw.drawDisc(graphics, cx, cy, radius, color);
    }

    static void roundedRect(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                            int radius, int color) {
        GlassUiDraw.roundedRect(graphics, x, y, w, h, radius, color);
    }

    /** 行扫描绘制抗锯齿大圆角矩形（可选纵向渐变）。 */
    static void roundedGradient(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                int radius, int topColor, int bottomColor) {
        GlassUiDraw.roundedGradient(graphics, x, y, w, h, radius, topColor, bottomColor);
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

    /** 绘制带柔和投影与可选性能影响徽章的玻璃拟态悬浮提示框，自动避开屏幕边缘。 */
    static void drawTooltip(GuiGraphicsExtractor graphics, Font font, Component text,
                            ImpactLevel impact, boolean chinese,
                            int mouseX, int mouseY, int screenW, int screenH) {
        GlassUiTooltip.drawTooltip(graphics, font, text, impact, chinese,
            mouseX, mouseY, screenW, screenH);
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
