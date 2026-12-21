package com.xgdt.dx12.gui;

import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;

/**
 * 玻璃拟态悬浮提示框绘制（带柔和投影与可选性能影响评级徽章）。
 */
final class GlassUiTooltip {
    private GlassUiTooltip() {
    }

    /**
     * 绘制带柔和投影与可选性能影响徽章的玻璃拟态悬浮提示框，自动避开屏幕边缘。
     */
    static void drawTooltip(GuiGraphicsExtractor graphics, Font font, Component text,
                            Dx12GlassUi.ImpactLevel impact, boolean chinese,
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

        boolean dark = Dx12GlassUi.isDark();
        int bg = dark ? 0xE810151C : 0xF2F7F9FC;
        int border = dark ? 0x33FFFFFF : 0x24000000;
        int radius = 10;

        // 投影 + 外框微光 + 玻璃底色
        GlassUiDraw.roundedRect(graphics, x - 1, y + 3, boxW + 2, boxH, radius + 2, Dx12GlassUi.shadow());
        GlassUiDraw.roundedRect(graphics, x - 1, y - 1, boxW + 2, boxH + 2, radius + 1, border);
        GlassUiDraw.roundedRect(graphics, x, y, boxW, boxH, radius, bg);

        int drawY = y + padY;
        int bodyColor = Dx12GlassUi.text();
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
            graphics.text(font, impactPrefix, prefixX, prefixY, Dx12GlassUi.textDim());

            int pillX = prefixX + font.width(impactPrefix);
            int pillY = drawY;
            int pillH = 12;
            GlassUiDraw.roundedRect(graphics, pillX, pillY, badgeW, pillH, 6,
                Dx12GlassUi.alphaMul(badgeColor, dark ? 0.22f : 0.16f));
            graphics.text(font, impactBadge, pillX + 5, pillY + (pillH - font.lineHeight) / 2 + 1, badgeColor);
        }
    }
}
