package com.xgdt.dx12.gui;

import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;

/**
 * Sodium 0.9.4 flat translucent color palette and crisp rectangle helpers.
 */
final class VideoSettingsPalette {
    // Accent (Sodium default mint/teal)
    static final int THEME = 0xFF94E4D3;
    static final int THEME_LIGHTER = 0xFFCCFDEE;
    static final int THEME_DARKER = 0xFF7A9E9E;
    static final int THEME_DIM = 0xD094E4D3;

    // Foreground
    static final int FG = 0xFFFFFFFF;
    static final int FG_DISABLED = 0xFFAAAAAA;
    static final int FG_SAVED = 0xFF94E4D3;

    // Flat translucent dark surfaces
    static final int BG_LIGHT = 0x40000000;
    static final int BG_MEDIUM = 0x60000000;
    static final int BG_DEFAULT = 0x90000000;
    static final int BG_DARKER = 0xB0000000;
    static final int BG_HOVER = 0xE0000000;
    static final int BG_OVERLAY = 0xEA000000;

    // Impact / status colors
    static final int IMPACT_LOW = 0xFF86EFAC;
    static final int IMPACT_MEDIUM = 0xFFFDE68A;
    static final int IMPACT_HIGH = 0xFFFB923C;
    static final int IMPACT_VERY_HIGH = 0xFFF87171;
    static final int WARN_BG = 0xB02A2008;
    static final int WARN_BORDER = 0xFFE5B54B;
    static final int WARN_TEXT = 0xFFFDE68A;
    static final int STATUS_OK = 0xFF94E4D3;
    static final int STATUS_ERR = 0xFFF87171;

    private VideoSettingsPalette() {
    }

    static void drawBorder(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        if (w <= 0 || h <= 0) {
            return;
        }
        g.fill(x, y, x + w, y + 1, color);
        g.fill(x, y + h - 1, x + w, y + h, color);
        g.fill(x, y + 1, x + 1, y + h - 1, color);
        g.fill(x + w - 1, y + 1, x + w, y + h - 1, color);
    }

    static void drawFlatButton(GuiGraphicsExtractor g, Font font, String label,
                               int x, int y, int w, int h,
                               boolean hovered, boolean enabled, boolean accentBorder) {
        int bg = !enabled ? BG_LIGHT : (hovered ? BG_HOVER : BG_DEFAULT);
        int fg = enabled ? FG : FG_DISABLED;
        g.fill(x, y, x + w, y + h, bg);
        if (enabled && hovered) {
            drawBorder(g, x, y, w, h, accentBorder ? THEME : FG);
        } else if (enabled && accentBorder) {
            g.fill(x, y + h - 1, x + w, y + h, THEME);
        }
        int tx = x + (w - font.width(label)) / 2;
        int ty = y + (h - font.lineHeight) / 2 + 1;
        g.text(font, label, tx, ty, fg, true);
    }

    static int impactColor(Dx12GlassUi.ImpactLevel impact) {
        if (impact == null) {
            return FG_DISABLED;
        }
        return switch (impact) {
            case LOW -> IMPACT_LOW;
            case MEDIUM -> IMPACT_MEDIUM;
            case HIGH -> IMPACT_HIGH;
            case VERY_HIGH -> IMPACT_VERY_HIGH;
        };
    }

    static void drawTooltip(GuiGraphicsExtractor g, Font font, Component text,
                            Dx12GlassUi.ImpactLevel impact, boolean chinese,
                            int mouseX, int mouseY, int screenW, int screenH) {
        int maxTextW = Math.min(200, Math.max(100, screenW - 20));
        List<FormattedCharSequence> lines = font.split(text, maxTextW);
        if (lines.isEmpty() && impact == null) {
            return;
        }
        int pad = 5;
        int lineStep = font.lineHeight + 2;
        int contentW = 0;
        for (FormattedCharSequence line : lines) {
            contentW = Math.max(contentW, font.width(line));
        }

        String impactPrefix = null;
        String impactLabel = null;
        int impactRowH = 0;
        if (impact != null) {
            impactPrefix = chinese ? "性能影响: " : "Impact: ";
            impactLabel = impact.label(chinese);
            contentW = Math.max(contentW, font.width(impactPrefix) + font.width(impactLabel));
            impactRowH = (lines.isEmpty() ? 0 : 4) + font.lineHeight;
        }

        int boxW = contentW + pad * 2;
        int textH = lines.isEmpty() ? 0 : lines.size() * lineStep - 2;
        int boxH = textH + impactRowH + pad * 2;

        int x = mouseX + 10;
        int y = mouseY + 12;
        if (x + boxW + 4 > screenW) {
            x = mouseX - boxW - 6;
        }
        if (y + boxH + 4 > screenH) {
            y = mouseY - boxH - 6;
        }
        x = Mth.clamp(x, 4, Math.max(4, screenW - boxW - 4));
        y = Mth.clamp(y, 4, Math.max(4, screenH - boxH - 4));

        g.fill(x, y, x + boxW, y + boxH, BG_OVERLAY);
        drawBorder(g, x, y, boxW, boxH, THEME);

        int drawY = y + pad;
        for (FormattedCharSequence line : lines) {
            g.text(font, line, x + pad, drawY, FG, true);
            drawY += lineStep;
        }
        if (impact != null) {
            if (!lines.isEmpty()) {
                drawY += 4;
            }
            g.text(font, impactPrefix, x + pad, drawY, FG_DISABLED, true);
            g.text(font, impactLabel, x + pad + font.width(impactPrefix), drawY,
                impactColor(impact), true);
        }
    }
}
