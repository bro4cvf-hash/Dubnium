package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.cursor.CursorTypes;
import com.xgdt.dx12.gui.VideoSettingsTypes.Row;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * Draws individual setting row controls (switches, cycle chips with chevrons,
 * vertically-aligned sliders, and readonly badges).
 */
final class VideoSettingsControls {
    private static final long ANIM_FAST = Dx12GlassUi.ANIM_FAST;

    private VideoSettingsControls() {
    }

    static void drawControl(GuiGraphicsExtractor graphics, Font font, VideoSettingsPalette pal,
                            Row row, int rowY, int textY, int controlRight, float hover,
                            boolean hovered, boolean enabled, boolean dragging) {
        switch (row.kind) {
            case READONLY -> drawReadonly(graphics, font, pal, controlRight, rowY, textY);
            case BOOLEAN -> {
                if (hovered && enabled) {
                    graphics.requestCursor(CursorTypes.POINTING_HAND);
                }
                drawSwitch(graphics, pal, row, controlRight, rowY, enabled, hover);
            }
            case CYCLE -> {
                if (hovered && enabled) {
                    graphics.requestCursor(CursorTypes.POINTING_HAND);
                }
                drawCycleChip(graphics, font, pal, row, controlRight, rowY, textY, enabled, hover);
            }
            case SLIDER -> {
                if (hovered && enabled) {
                    graphics.requestCursor(CursorTypes.RESIZE_EW);
                }
                drawSlider(graphics, font, pal, row, controlRight, rowY, textY, hover, enabled, dragging);
            }
        }
    }

    private static void drawReadonly(GuiGraphicsExtractor graphics, Font font,
                                     VideoSettingsPalette pal, int controlRight, int rowY, int textY) {
        Component value = VideoSettingsLayout.backendLabel();
        int vw = font.width(value);
        int pillW = vw + 12;
        int pillH = 16;
        int pillX = controlRight - pillW;
        int pillY = rowY + (VideoSettingsLayout.ROW_HEIGHT - pillH) / 2;
        Dx12GlassUi.roundedRect(graphics, pillX, pillY, pillW, pillH, pillH / 2,
            Dx12GlassUi.onSurface(0.06f));
        Dx12GlassUi.roundedOutline(graphics, pillX, pillY, pillW, pillH, pillH / 2, pal.divider);
        graphics.text(font, value, pillX + 6, pillY + (pillH - font.lineHeight) / 2 + 1,
            pal.textDim, false);
    }

    private static void drawCycleChip(GuiGraphicsExtractor graphics, Font font,
                                      VideoSettingsPalette pal, Row row, int controlRight,
                                      int rowY, int textY, boolean enabled, float hover) {
        Component value = row.valueText();
        int vw = font.width(value);
        int chevSize = 7;
        int padX = 5;
        int chipH = VideoSettingsLayout.CHIP_HEIGHT;
        int chipW = vw + (chevSize + 3) * 2 + padX * 2;
        int chipX = controlRight - chipW;
        int chipY = rowY + (VideoSettingsLayout.ROW_HEIGHT - chipH) / 2;

        int bg = enabled
            ? Dx12GlassUi.onSurface(0.07f + 0.06f * hover)
            : Dx12GlassUi.onSurface(0.03f);
        Dx12GlassUi.roundedRect(graphics, chipX, chipY, chipW, chipH, chipH / 2, bg);
        if (enabled && hover > 0.05f) {
            Dx12GlassUi.roundedOutline(graphics, chipX, chipY, chipW, chipH, chipH / 2,
                Dx12GlassUi.lerpColor(pal.border, Dx12GlassUi.alphaMul(pal.accent, 0.55f), hover));
        } else {
            Dx12GlassUi.roundedOutline(graphics, chipX, chipY, chipW, chipH, chipH / 2, pal.divider);
        }

        int chevColor = enabled
            ? Dx12GlassUi.lerpColor(pal.textMuted, pal.textDim, hover)
            : Dx12GlassUi.alphaMul(pal.textMuted, 0.5f);
        int chevY = chipY + (chipH - chevSize) / 2;
        Dx12GlassUi.drawIcon(graphics, GlassUiAtlas.Icon.CHEVRON_LEFT, chipX + padX, chevY,
            chevSize, chevColor);
        Dx12GlassUi.drawIcon(graphics, GlassUiAtlas.Icon.CHEVRON_RIGHT,
            chipX + chipW - padX - chevSize, chevY, chevSize, chevColor);

        int labelX = chipX + (chipW - vw) / 2;
        int labelY = chipY + (chipH - font.lineHeight) / 2 + 1;
        graphics.text(font, value, labelX, labelY, enabled ? pal.text : pal.textMuted, false);
    }

    private static void drawSlider(GuiGraphicsExtractor graphics, Font font,
                                   VideoSettingsPalette pal, Row row, int controlRight,
                                   int rowY, int textY, float hover, boolean enabled,
                                   boolean dragging) {
        Component value = row.valueText();
        int valueColW = row.sliderValueColW(font);
        int valueX = controlRight - font.width(value);
        float active = dragging ? 1f : hover;

        graphics.text(font, value, valueX, textY,
            enabled ? Dx12GlassUi.lerpColor(pal.textDim, pal.text, active) : pal.textMuted, false);

        int sliderX = controlRight - valueColW - VideoSettingsLayout.VALUE_GAP
            - VideoSettingsLayout.SLIDER_WIDTH;
        int trackH = VideoSettingsLayout.SLIDER_TRACK_HEIGHT;
        int trackY = rowY + (VideoSettingsLayout.ROW_HEIGHT - trackH) / 2;
        float frac = Mth.clamp((float) row.sliderFraction(), 0f, 1f);

        int trackColor = enabled
            ? Dx12GlassUi.onSurface(0.16f + 0.10f * active)
            : Dx12GlassUi.onSurface(0.09f);
        Dx12GlassUi.roundedRect(graphics, sliderX, trackY, VideoSettingsLayout.SLIDER_WIDTH,
            trackH, 1, trackColor);

        int thumbR = dragging ? 6 : 5;
        int thumbCenterX = sliderX + Math.round(frac * VideoSettingsLayout.SLIDER_WIDTH);
        int fillW = thumbCenterX - sliderX;
        if (fillW > 0) {
            int fillColor = enabled
                ? Dx12GlassUi.lerpColor(Dx12GlassUi.alphaMul(pal.accent, 0.85f), pal.accent, active)
                : Dx12GlassUi.alphaMul(pal.accent, 0.30f);
            Dx12GlassUi.roundedRect(graphics, sliderX, trackY, fillW, trackH, 1, fillColor);
        }

        int thumbCenterY = rowY + VideoSettingsLayout.ROW_HEIGHT / 2;
        if (enabled && active > 0.05f) {
            Dx12GlassUi.drawDisc(graphics, thumbCenterX, thumbCenterY, thumbR + 3,
                Dx12GlassUi.alphaMul(pal.accent, 0.22f * active));
        }
        int thumbColor = enabled
            ? (dragging ? pal.accent : Dx12GlassUi.lerpColor(pal.border, pal.accent, active))
            : Dx12GlassUi.alphaMul(pal.text, 0.35f);
        Dx12GlassUi.drawDisc(graphics, thumbCenterX, thumbCenterY, thumbR, thumbColor);
        if (enabled && !dragging) {
            Dx12GlassUi.drawDisc(graphics, thumbCenterX, thumbCenterY, thumbR - 1, 0xFFFFFFFF);
        }
    }

    private static void drawSwitch(GuiGraphicsExtractor graphics, VideoSettingsPalette pal,
                                   Row row, int controlRight, int rowY, boolean enabled,
                                   float hover) {
        boolean checked = (Boolean) row.option.get();
        float t = row.switchAnim.target(checked ? 1f : 0f, ANIM_FAST);
        int sw = VideoSettingsLayout.SWITCH_WIDTH;
        int sh = VideoSettingsLayout.SWITCH_HEIGHT;
        int x = controlRight - sw;
        int y = rowY + (VideoSettingsLayout.ROW_HEIGHT - sh) / 2;

        int offBg = Dx12GlassUi.onSurface(0.16f + 0.06f * hover);
        int trackColor = enabled
            ? Dx12GlassUi.lerpColor(offBg, pal.accent, t)
            : Dx12GlassUi.onSurface(0.07f);
        Dx12GlassUi.roundedRect(graphics, x, y, sw, sh, sh / 2, trackColor);
        if (!checked || !enabled) {
            Dx12GlassUi.roundedOutline(graphics, x, y, sw, sh, sh / 2, pal.divider);
        }

        int knob = sh - 4;
        int travel = sw - knob - 4;
        int knobX = x + 2 + Math.round(t * travel);
        int knobColor = enabled ? 0xFFFFFFFF : Dx12GlassUi.alphaMul(pal.text, 0.50f);
        Dx12GlassUi.drawDisc(graphics, knobX + knob / 2, y + sh / 2, knob / 2, knobColor);
    }
}
