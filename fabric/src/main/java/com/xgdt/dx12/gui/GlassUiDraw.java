package com.xgdt.dx12.gui;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;

/**
 * Smooth vector primitives backed by {@link GlassUiAtlas} (linearly sampled SDF
 * corners, hairline borders, diffused shadows, discs, and crisp icons).
 *
 * <p>Falls back to solid fills if the atlas texture is unavailable (e.g. headless tests).
 */
final class GlassUiDraw {
    private GlassUiDraw() {
    }

    static void drawThemeButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                boolean hovered) {
        roundedRect(graphics, x, y, size, size, size / 2,
            Dx12GlassUi.onSurface(hovered ? 0.14f : 0.05f));
        if (hovered) {
            roundedOutline(graphics, x, y, size, size, size / 2, Dx12GlassUi.border());
        }
        int pad = Math.max(4, size / 4);
        drawIcon(graphics, Dx12GlassUi.isDark() ? GlassUiAtlas.Icon.SUN : GlassUiAtlas.Icon.MOON,
            x + pad, y + pad, size - pad * 2, hovered ? Dx12GlassUi.text() : Dx12GlassUi.textDim());
    }

    static void drawAccentButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                 boolean hovered) {
        roundedRect(graphics, x, y, size, size, size / 2,
            Dx12GlassUi.onSurface(hovered ? 0.14f : 0.05f));
        if (hovered) {
            roundedOutline(graphics, x, y, size, size, size / 2,
                Dx12GlassUi.alphaMul(Dx12GlassUi.accent(), 0.5f));
        }
        int r = Math.max(4, (size - 10) / 2);
        int cx = x + size / 2;
        int cy = y + size / 2;
        if (hovered) {
            drawDisc(graphics, cx, cy, r + 2, Dx12GlassUi.alphaMul(Dx12GlassUi.accent(), 0.25f));
        }
        drawDisc(graphics, cx, cy, r, Dx12GlassUi.accent());
    }

    static void drawCloseButton(GuiGraphicsExtractor graphics, int x, int y, int size,
                                boolean hovered) {
        roundedRect(graphics, x, y, size, size, size / 2,
            hovered ? 0x33EF4444 : Dx12GlassUi.onSurface(0.05f));
        if (hovered) {
            roundedOutline(graphics, x, y, size, size, size / 2, 0x66EF4444);
        }
        int pad = Math.max(4, size / 4);
        drawIcon(graphics, GlassUiAtlas.Icon.CLOSE,
            x + pad, y + pad, size - pad * 2, hovered ? 0xFFFCA5A5 : Dx12GlassUi.textDim());
    }

    static void drawIcon(GuiGraphicsExtractor graphics, GlassUiAtlas.Icon icon,
                         int x, int y, int size, int color) {
        if ((color >>> 24) == 0 || size <= 0) {
            return;
        }
        if (!GlassUiAtlas.ensureReady()) {
            graphics.fill(x, y, x + size, y + size, color);
            return;
        }
        graphics.blit(RenderPipelines.GUI_TEXTURED, GlassUiAtlas.TEXTURE_ID,
            x, y, icon.u(), icon.v(), size, size,
            GlassUiAtlas.ICON_SIZE, GlassUiAtlas.ICON_SIZE,
            GlassUiAtlas.SIZE, GlassUiAtlas.SIZE, color);
    }

    /** Smooth anti-aliased disc centered at (cx, cy). */
    static void drawDisc(GuiGraphicsExtractor graphics, int cx, int cy, int radius, int color) {
        if ((color >>> 24) == 0 || radius <= 0) {
            return;
        }
        int d = radius * 2;
        if (!GlassUiAtlas.ensureReady()) {
            graphics.fill(cx - radius, cy - radius, cx + radius, cy + radius, color);
            return;
        }
        boolean lg = radius >= 9;
        int ox = lg ? GlassUiAtlas.CIRCLE_LG_X : GlassUiAtlas.CIRCLE_SM_X;
        int oy = lg ? GlassUiAtlas.CIRCLE_LG_Y : GlassUiAtlas.CIRCLE_SM_Y;
        int sz = lg ? GlassUiAtlas.CIRCLE_LG_SIZE : GlassUiAtlas.CIRCLE_SM_SIZE;
        graphics.blit(RenderPipelines.GUI_TEXTURED, GlassUiAtlas.TEXTURE_ID,
            cx - radius, cy - radius, ox + 0.5f, oy + 0.5f, d, d,
            sz - 1, sz - 1, GlassUiAtlas.SIZE, GlassUiAtlas.SIZE, color);
    }

    static void roundedRect(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                            int radius, int color) {
        if (w <= 0 || h <= 0 || (color >>> 24) == 0) {
            return;
        }
        int r = Math.min(radius, Math.min(w / 2, h / 2));
        if (r <= 0 || !GlassUiAtlas.ensureReady()) {
            graphics.fill(x, y, x + w, y + h, color);
            return;
        }
        if (w == h && r * 2 == w) {
            boolean lg = r >= 9;
            int ox = lg ? GlassUiAtlas.CIRCLE_LG_X : GlassUiAtlas.CIRCLE_SM_X;
            int oy = lg ? GlassUiAtlas.CIRCLE_LG_Y : GlassUiAtlas.CIRCLE_SM_Y;
            int sz = lg ? GlassUiAtlas.CIRCLE_LG_SIZE : GlassUiAtlas.CIRCLE_SM_SIZE;
            graphics.blit(RenderPipelines.GUI_TEXTURED, GlassUiAtlas.TEXTURE_ID,
                x, y, ox + 0.5f, oy + 0.5f, w, h,
                sz - 1, sz - 1, GlassUiAtlas.SIZE, GlassUiAtlas.SIZE, color);
            return;
        }

        boolean lg = r >= 9;
        int ox = lg ? GlassUiAtlas.CIRCLE_LG_X : GlassUiAtlas.CIRCLE_SM_X;
        int oy = lg ? GlassUiAtlas.CIRCLE_LG_Y : GlassUiAtlas.CIRCLE_SM_Y;
        int q = (lg ? GlassUiAtlas.CIRCLE_LG_SIZE : GlassUiAtlas.CIRCLE_SM_SIZE) / 2;
        int reg = q - 1;
        int midW = w - r * 2;
        int midH = h - r * 2;

        // 4 seamless anti-aliased corner quadrants
        blitAtlas(graphics, x, y, ox + 0.5f, oy + 0.5f, r, r, reg, reg, color);
        blitAtlas(graphics, x + w - r, y, ox + q + 0.5f, oy + 0.5f, r, r, reg, reg, color);
        blitAtlas(graphics, x, y + h - r, ox + 0.5f, oy + q + 0.5f, r, r, reg, reg, color);
        blitAtlas(graphics, x + w - r, y + h - r, ox + q + 0.5f, oy + q + 0.5f, r, r, reg, reg, color);

        // Straight center & edge fills (exact integer rects, zero double-blend)
        if (midW > 0) {
            graphics.fill(x + r, y, x + w - r, y + h, color);
        }
        if (midH > 0) {
            graphics.fill(x, y + r, x + r, y + h - r, color);
            graphics.fill(x + w - r, y + r, x + w, y + h - r, color);
        }
    }

    /** Smooth hairline rounded border with zero alpha double-blending. */
    static void roundedOutline(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                               int radius, int color) {
        if (w <= 0 || h <= 0 || (color >>> 24) == 0 || !GlassUiAtlas.ensureReady()) {
            return;
        }
        int r = Math.min(radius, Math.min(w / 2, h / 2));
        if (r <= 1) {
            graphics.outline(x, y, w, h, color);
            return;
        }
        boolean lg = r >= 9;
        int ox = lg ? GlassUiAtlas.RING_LG_X : GlassUiAtlas.RING_SM_X;
        int oy = lg ? GlassUiAtlas.RING_LG_Y : GlassUiAtlas.RING_SM_Y;
        int q = (lg ? GlassUiAtlas.RING_LG_SIZE : GlassUiAtlas.RING_SM_SIZE) / 2;
        int reg = q - 1;
        int midW = w - r * 2;
        int midH = h - r * 2;

        blitAtlas(graphics, x, y, ox + 0.5f, oy + 0.5f, r, r, reg, reg, color);
        blitAtlas(graphics, x + w - r, y, ox + q + 0.5f, oy + 0.5f, r, r, reg, reg, color);
        blitAtlas(graphics, x, y + h - r, ox + 0.5f, oy + q + 0.5f, r, r, reg, reg, color);
        blitAtlas(graphics, x + w - r, y + h - r, ox + q + 0.5f, oy + q + 0.5f, r, r, reg, reg, color);

        if (midW > 0) {
            graphics.fill(x + r, y, x + w - r, y + 1, color);
            graphics.fill(x + r, y + h - 1, x + w - r, y + h, color);
        }
        if (midH > 0) {
            graphics.fill(x, y + r, x + 1, y + h - r, color);
            graphics.fill(x + w - 1, y + r, x + w, y + h - r, color);
        }
    }

    /** Soft diffused elevation shadow behind a rounded panel or tooltip. */
    static void drawPanelShadow(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                int radius, int spread, int offsetY, int color) {
        if (w <= 0 || h <= 0 || (color >>> 24) == 0 || !GlassUiAtlas.ensureReady()) {
            return;
        }
        int sx = x - spread;
        int sy = y - spread + offsetY;
        int sw = w + spread * 2;
        int sh = h + spread * 2;
        int r = Math.min(radius + spread, Math.min(sw / 2, sh / 2));
        int ox = GlassUiAtlas.SHADOW_X;
        int oy = GlassUiAtlas.SHADOW_Y;
        int q = GlassUiAtlas.SHADOW_SIZE / 2;
        int reg = q - 1;
        int midW = sw - r * 2;
        int midH = sh - r * 2;

        blitAtlas(graphics, sx, sy, ox + 0.5f, oy + 0.5f, r, r, reg, reg, color);
        blitAtlas(graphics, sx + sw - r, sy, ox + q + 0.5f, oy + 0.5f, r, r, reg, reg, color);
        blitAtlas(graphics, sx, sy + sh - r, ox + 0.5f, oy + q + 0.5f, r, r, reg, reg, color);
        blitAtlas(graphics, sx + sw - r, sy + sh - r, ox + q + 0.5f, oy + q + 0.5f, r, r, reg, reg, color);

        if (midW > 0) {
            blitAtlas(graphics, sx + r, sy, ox + q - 0.5f, oy + 0.5f, midW, r, 1, reg, color);
            blitAtlas(graphics, sx + r, sy + sh - r, ox + q - 0.5f, oy + q + 0.5f, midW, r, 1, reg, color);
        }
        if (midH > 0) {
            blitAtlas(graphics, sx, sy + r, ox + 0.5f, oy + q - 0.5f, r, midH, reg, 1, color);
            blitAtlas(graphics, sx + sw - r, sy + r, ox + q + 0.5f, oy + q - 0.5f, r, midH, reg, 1, color);
        }
        if (midW > 0 && midH > 0) {
            graphics.fill(sx + r, sy + r, sx + sw - r, sy + sh - r, color);
        }
    }

    /**
     * Unified rounded window split vertically at {@code splitX} with zero alpha
     * double-blending between the sidebar rail and content pane.
     */
    static void drawSplitRoundedWindow(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                       int splitX, int radius, int leftColor, int rightColor,
                                       int borderColor, int shadowColor) {
        drawPanelShadow(graphics, x, y, w, h, radius, 12, 4, shadowColor);
        int r = Math.min(radius, Math.min(Math.min(splitX - x, x + w - splitX), h / 2));
        if (r <= 0 || !GlassUiAtlas.ensureReady()) {
            graphics.fill(x, y, splitX, y + h, leftColor);
            graphics.fill(splitX, y, x + w, y + h, rightColor);
            return;
        }
        boolean lg = r >= 9;
        int ox = lg ? GlassUiAtlas.CIRCLE_LG_X : GlassUiAtlas.CIRCLE_SM_X;
        int oy = lg ? GlassUiAtlas.CIRCLE_LG_Y : GlassUiAtlas.CIRCLE_SM_Y;
        int q = (lg ? GlassUiAtlas.CIRCLE_LG_SIZE : GlassUiAtlas.CIRCLE_SM_SIZE) / 2;
        int reg = q - 1;

        // Left sidebar rail: TL + BL corners + straight strips (never overlaps right pane)
        blitAtlas(graphics, x, y, ox + 0.5f, oy + 0.5f, r, r, reg, reg, leftColor);
        blitAtlas(graphics, x, y + h - r, ox + 0.5f, oy + q + 0.5f, r, r, reg, reg, leftColor);
        graphics.fill(x, y + r, x + r, y + h - r, leftColor);
        graphics.fill(x + r, y, splitX, y + h, leftColor);

        // Right content pane: TR + BR corners + straight strips (starts strictly at splitX)
        blitAtlas(graphics, x + w - r, y, ox + q + 0.5f, oy + 0.5f, r, r, reg, reg, rightColor);
        blitAtlas(graphics, x + w - r, y + h - r, ox + q + 0.5f, oy + q + 0.5f, r, r, reg, reg, rightColor);
        graphics.fill(splitX, y, x + w - r, y + h, rightColor);
        graphics.fill(x + w - r, y + r, x + w, y + h - r, rightColor);

        roundedOutline(graphics, x, y, w, h, radius, borderColor);
    }

    /** Backwards-compatible rounded gradient helper using smooth atlas corners. */
    static void roundedGradient(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                int radius, int topColor, int bottomColor) {
        if (topColor == bottomColor) {
            roundedRect(graphics, x, y, w, h, radius, topColor);
            return;
        }
        roundedRect(graphics, x, y, w, h, radius, Dx12GlassUi.lerpColor(topColor, bottomColor, 0.45f));
    }

    private static void blitAtlas(GuiGraphicsExtractor graphics, int x, int y,
                                  float u, float v, int w, int h, int regW, int regH, int color) {
        if (w <= 0 || h <= 0) {
            return;
        }
        graphics.blit(RenderPipelines.GUI_TEXTURED, GlassUiAtlas.TEXTURE_ID,
            x, y, u, v, w, h, regW, regH, GlassUiAtlas.SIZE, GlassUiAtlas.SIZE, color);
    }
}
