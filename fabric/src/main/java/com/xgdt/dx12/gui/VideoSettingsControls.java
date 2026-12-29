package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.cursor.CursorTypes;
import com.xgdt.dx12.gui.VideoSettingsTypes.Row;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * Sodium 0.9.4 flat controls: 10x10 square tickbox, plain right-aligned cycling value,
 * hover-reveal rectangular slider (90x10 track), and muted readonly text.
 */
final class VideoSettingsControls {
    private VideoSettingsControls() {
    }

    static void drawControl(GuiGraphicsExtractor g, Font font, Row row,
                            int rowY, int textY, int controlRight,
                            boolean hovered, boolean enabled, boolean dragging) {
        switch (row.kind) {
            case READONLY -> drawReadonly(g, font, controlRight, textY);
            case BOOLEAN -> {
                if (hovered && enabled) {
                    g.requestCursor(CursorTypes.POINTING_HAND);
                }
                drawTickBox(g, row, controlRight, rowY, enabled);
            }
            case CYCLE -> {
                if (hovered && enabled) {
                    g.requestCursor(CursorTypes.POINTING_HAND);
                }
                drawValueText(g, font, row.valueText(), controlRight, textY, enabled);
            }
            case SLIDER -> {
                if (hovered && enabled) {
                    g.requestCursor(CursorTypes.RESIZE_EW);
                }
                if (enabled && (hovered || dragging)) {
                    drawSlider(g, font, row, controlRight, rowY, textY);
                } else {
                    drawValueText(g, font, row.valueText(), controlRight, textY, enabled);
                }
            }
        }
    }

    private static void drawReadonly(GuiGraphicsExtractor g, Font font,
                                     int controlRight, int textY) {
        Component value = VideoSettingsLayout.backendLabel();
        g.text(font, value, controlRight - font.width(value), textY,
            VideoSettingsPalette.FG_DISABLED, true);
    }

    private static void drawValueText(GuiGraphicsExtractor g, Font font,
                                      Component value, int controlRight, int textY,
                                      boolean enabled) {
        g.text(font, value, controlRight - font.width(value), textY,
            enabled ? VideoSettingsPalette.FG : VideoSettingsPalette.FG_DISABLED, true);
    }

    /** Sodium TickBoxControl: 10x10 square with 6x6 solid inner fill when checked. */
    private static void drawTickBox(GuiGraphicsExtractor g, Row row,
                                    int controlRight, int rowY, boolean enabled) {
        boolean checked = Boolean.TRUE.equals(row.currentValue());
        int size = VideoSettingsLayout.TICKBOX_SIZE;
        int x1 = controlRight - size;
        int y1 = rowY + (VideoSettingsLayout.ROW_H - size) / 2;
        int color = !enabled
            ? VideoSettingsPalette.FG_DISABLED
            : (checked ? VideoSettingsPalette.THEME : VideoSettingsPalette.FG);

        if (checked) {
            g.fill(x1 + 2, y1 + 2, x1 + size - 2, y1 + size - 2, color);
            VideoSettingsPalette.drawBorder(g, x1, y1, size, size, color);
        } else {
            // Sodium 3px corner brackets for unchecked state
            int c = 3;
            g.fill(x1, y1, x1 + c, y1 + 1, color);
            g.fill(x1, y1, x1 + 1, y1 + c, color);
            g.fill(x1 + size - c, y1, x1 + size, y1 + 1, color);
            g.fill(x1 + size - 1, y1, x1 + size, y1 + c, color);
            g.fill(x1, y1 + size - 1, x1 + c, y1 + size, color);
            g.fill(x1, y1 + size - c, x1 + 1, y1 + size, color);
            g.fill(x1 + size - c, y1 + size - 1, x1 + size, y1 + size, color);
            g.fill(x1 + size - 1, y1 + size - c, x1 + size, y1 + size, color);
        }
    }

    /** Sodium SliderControl: 90x10 track with 4px rectangular thumb + value on its left. */
    private static void drawSlider(GuiGraphicsExtractor g, Font font, Row row,
                                   int controlRight, int rowY, int textY) {
        int sliderW = VideoSettingsLayout.SLIDER_W;
        int sliderH = VideoSettingsLayout.SLIDER_H;
        int sliderX = controlRight - sliderW;
        int sliderY = rowY + (VideoSettingsLayout.ROW_H - sliderH) / 2;

        // Track background + 1px center rail
        int centerY = rowY + VideoSettingsLayout.ROW_H / 2;
        g.fill(sliderX, centerY - 1, sliderX + sliderW, centerY, VideoSettingsPalette.FG);

        // Filled portion in theme tint
        float frac = Mth.clamp((float) row.sliderFraction(), 0f, 1f);
        int thumbW = 4;
        int thumbX = sliderX + Math.round(frac * (sliderW - thumbW));
        if (thumbX > sliderX) {
            g.fill(sliderX, centerY - 1, thumbX, centerY + 1, VideoSettingsPalette.THEME);
        }

        // Solid rectangular thumb
        g.fill(thumbX, sliderY, thumbX + thumbW, sliderY + sliderH,
            VideoSettingsPalette.THEME_LIGHTER);

        // Crisp value text to the left of the slider track
        Component value = row.valueText();
        int valueX = sliderX - VideoSettingsLayout.VALUE_GAP - font.width(value);
        g.text(font, value, valueX, textY, VideoSettingsPalette.FG, true);
    }
}
