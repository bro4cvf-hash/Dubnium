package com.xgdt.dx12.gui;

import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;

/**
 * Crisp glassmorphism tooltip with diffused shadow, hairline border,
 * shadow-free typography, and optional performance impact badge.
 */
final class GlassUiTooltip {
    private GlassUiTooltip() {
    }

    static void drawTooltip(GuiGraphicsExtractor graphics, Font font, Component text,
                            Dx12GlassUi.ImpactLevel impact, boolean chinese,
                            int mouseX, int mouseY, int screenW, int screenH) {
        int maxTextW = Math.min(210, Math.max(110, screenW - 24));
        List<FormattedCharSequence> lines = font.split(text, maxTextW);
        if (lines.isEmpty() && impact == null) {
            return;
        }
        int padX = 8;
        int padY = 6;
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
            badgeW = font.width(impactBadge) + 8;
            int impactW = font.width(impactPrefix) + badgeW;
            boxTextW = Math.max(boxTextW, impactW);
            impactRowH = (lines.isEmpty() ? 0 : 5) + 12;
        }

        int boxW = boxTextW + padX * 2;
        int textBlockH = lines.isEmpty() ? 0 : lines.size() * lineStep - lineGap;
        int boxH = textBlockH + impactRowH + padY * 2;

        int x = mouseX + 10;
        int y = mouseY + 12;
        if (x + boxW + 6 > screenW) {
            x = mouseX - boxW - 8;
        }
        if (y + boxH + 6 > screenH) {
            y = mouseY - boxH - 8;
        }
        x = Mth.clamp(x, 6, Math.max(6, screenW - boxW - 6));
        y = Mth.clamp(y, 6, Math.max(6, screenH - boxH - 6));

        boolean dark = Dx12GlassUi.isDark();
        int bg = dark ? 0xF00D1219 : 0xF7FFFFFF;
        int border = dark ? 0x26FFFFFF : 0x1F0F172A;
        int radius = 7;

        GlassUiDraw.drawPanelShadow(graphics, x, y, boxW, boxH, radius, 8, 3, Dx12GlassUi.shadow());
        GlassUiDraw.roundedRect(graphics, x, y, boxW, boxH, radius, bg);
        GlassUiDraw.roundedOutline(graphics, x, y, boxW, boxH, radius, border);

        int drawY = y + padY;
        int bodyColor = Dx12GlassUi.text();
        for (FormattedCharSequence line : lines) {
            graphics.text(font, line, x + padX, drawY, bodyColor, false);
            drawY += lineStep;
        }

        if (impact != null) {
            if (!lines.isEmpty()) {
                drawY += 4;
            }
            int badgeColor = impact.color(dark);
            int prefixX = x + padX;
            int pillH = 12;
            int prefixY = drawY + (pillH - font.lineHeight) / 2;
            graphics.text(font, impactPrefix, prefixX, prefixY, Dx12GlassUi.textDim(), false);

            int pillX = prefixX + font.width(impactPrefix);
            GlassUiDraw.roundedRect(graphics, pillX, drawY, badgeW, pillH, pillH / 2,
                Dx12GlassUi.alphaMul(badgeColor, dark ? 0.20f : 0.14f));
            graphics.text(font, impactBadge, pillX + 4, prefixY, badgeColor, false);
        }
    }
}
