package com.xgdt.dx12.gui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * Shared glassmorphism design system for DX12 settings screens: compact sizing,
 * high-contrast dark/light slate-glass palettes, accent switching, smooth vector
 * primitives, and easing animation helpers.
 */
final class Dx12GlassUi {
    /** Compact floating dialog dimensions (GUI units): comfortable at scale 2, 3, and 4. */
    static final int DESIGN_WIDTH = 640;
    static final int DESIGN_HEIGHT = 380;

    static final long ANIM_FAST = 140_000_000L;
    static final long ANIM_NORMAL = 200_000_000L;

    /** Curated accent palette: sky cyan, emerald, amber, violet, rose. */
    private static final int[] ACCENTS = {
        0xFF38BDF8, 0xFF4ADE80, 0xFFFBBF24, 0xFFA78BFA, 0xFFFB7185
    };

    private static boolean dark = true;
    private static int accentIndex = 3;

    private Dx12GlassUi() {
    }

    // ------------------------------------------------------------------
    // Theme & Accent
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

    /** High-contrast foreground text suitable for placing on top of {@link #accent()}. */
    static int onAccentText() {
        int c = accent();
        int r = (c >> 16) & 0xFF;
        int g = (c >> 8) & 0xFF;
        int b = c & 0xFF;
        float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        return lum > 140f ? 0xFF0B1117 : 0xFFFFFFFF;
    }

    static int text() {
        return dark ? 0xFFF1F5F9 : 0xFF0F172A;
    }

    static int textDim() {
        return dark ? 0xFF94A3B8 : 0xFF475569;
    }

    static int textMuted() {
        return dark ? 0xFF64748B : 0xFF94A3B8;
    }

    static int border() {
        return dark ? 0x1FFFFFFF : 0x1A0F172A;
    }

    static int divider() {
        return dark ? 0x14FFFFFF : 0x120F172A;
    }

    static int rowBg() {
        return dark ? 0x0AFFFFFF : 0x080F172A;
    }

    static int rowBgHover() {
        return dark ? 0x17FFFFFF : 0x120F172A;
    }

    static int panelBg() {
        return dark ? 0xD811161E : 0xEBF4F7FB;
    }

    static int navBg() {
        return dark ? 0xE60B0F16 : 0xF0E8EEF5;
    }

    static int panelTop() {
        return panelBg();
    }

    static int panelBottom() {
        return panelBg();
    }

    static int navTop() {
        return navBg();
    }

    static int navBottom() {
        return navBg();
    }

    static int shadow() {
        return dark ? 0x70000000 : 0x38000000;
    }

    static int fieldBg() {
        return dark ? 0x12FFFFFF : 0x0F0F172A;
    }

    static int fieldBgFocus() {
        return dark ? 0x1EFFFFFF : 0x190F172A;
    }

    static int onSurface(float alpha) {
        return alphaMul(dark ? 0xFFFFFFFF : 0xFF0F172A, alpha);
    }

    // ------------------------------------------------------------------
    // Drawing primitive delegates
    // ------------------------------------------------------------------

    static void drawThemeButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                boolean hovered) {
        GlassUiDraw.drawThemeButton(graphics, x, y, size, hovered);
    }

    static void drawAccentButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                 boolean hovered) {
        GlassUiDraw.drawAccentButton(graphics, x, y, size, hovered);
    }

    static void drawCloseButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                boolean hovered) {
        GlassUiDraw.drawCloseButton(graphics, x, y, size, hovered);
    }

    static void drawIcon(GuiGraphicsExtractor graphics, GlassUiAtlas.Icon icon,
                         int x, int y, int size, int color) {
        GlassUiDraw.drawIcon(graphics, icon, x, y, size, color);
    }

    static void drawDisc(GuiGraphicsExtractor graphics, int cx, int cy, int radius, int color) {
        GlassUiDraw.drawDisc(graphics, cx, cy, radius, color);
    }

    static void roundedRect(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                            int radius, int color) {
        GlassUiDraw.roundedRect(graphics, x, y, w, h, radius, color);
    }

    static void roundedOutline(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                               int radius, int color) {
        GlassUiDraw.roundedOutline(graphics, x, y, w, h, radius, color);
    }

    static void drawPanelShadow(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                int radius, int spread, int offsetY, int color) {
        GlassUiDraw.drawPanelShadow(graphics, x, y, w, h, radius, spread, offsetY, color);
    }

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
    // Performance impact badge & glass tooltip
    // ------------------------------------------------------------------

    enum ImpactLevel {
        LOW("低", "Low", 0xFF4ADE80, 0xFF15803D),
        MEDIUM("中", "Medium", 0xFFFBBF24, 0xFFB45309),
        HIGH("高", "High", 0xFFFB923C, 0xFFC2410C),
        VERY_HIGH("极高", "Very High", 0xFFF87171, 0xFFB91C1C);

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

    /** Smooth easeOutCubic value animator for hover, tab slide, and switches. */
    static final class Anim {
        private float value;
        private float target;
        private float from;
        private long startNanos;
        private long durationNanos;
        private boolean initialized;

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
