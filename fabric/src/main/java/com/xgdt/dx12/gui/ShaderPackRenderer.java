package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.cursor.CursorTypes;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * Renders {@link Dx12ShaderPackScreen} using the unified glass design system
 * and smooth SDF vector atlas primitives.
 */
final class ShaderPackRenderer {
    private static final long ANIM_FAST = Dx12GlassUi.ANIM_FAST;

    private int text, textDim, textMuted, accent, onAccent;
    private int border, divider, rowBg, rowBgHover, panelBg, navBg, shadow;

    private final Map<Integer, Dx12GlassUi.Anim> packAnims = new HashMap<>();
    private final Map<Integer, Dx12GlassUi.Anim> settingAnims = new HashMap<>();
    private final Map<Integer, Dx12GlassUi.Anim> settingSwitchAnims = new HashMap<>();
    private final Dx12GlassUi.Anim enabledAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim reloadAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim folderAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim doneAnim = new Dx12GlassUi.Anim();

    void refreshPalette() {
        this.text = Dx12GlassUi.text();
        this.textDim = Dx12GlassUi.textDim();
        this.textMuted = Dx12GlassUi.textMuted();
        this.accent = Dx12GlassUi.accent();
        this.onAccent = Dx12GlassUi.onAccentText();
        this.border = Dx12GlassUi.border();
        this.divider = Dx12GlassUi.divider();
        this.rowBg = Dx12GlassUi.rowBg();
        this.rowBgHover = Dx12GlassUi.rowBgHover();
        this.panelBg = Dx12GlassUi.panelBg();
        this.navBg = Dx12GlassUi.navBg();
        this.shadow = Dx12GlassUi.shadow();
    }

    void drawPanels(GuiGraphicsExtractor graphics, ShaderPackLayout lay) {
        GlassUiDraw.drawSplitRoundedWindow(graphics, lay.winX, lay.winY, lay.winW, lay.winH,
            lay.settingsX, ShaderPackLayout.PANEL_RADIUS, this.navBg, this.panelBg,
            this.border, this.shadow);
        graphics.fill(lay.settingsX, lay.winY + 1, lay.settingsX + 1, lay.winY + lay.winH - 1, this.divider);
        graphics.fill(lay.listX + 1, lay.headerBottom, lay.winX + lay.winW - 1, lay.headerBottom + 1, this.divider);
        graphics.fill(lay.settingsX + 1, lay.footerTop, lay.winX + lay.winW - 1, lay.footerTop + 1, this.divider);
    }

    void drawTopButtons(GuiGraphicsExtractor graphics, ShaderPackLayout lay, int mouseX, int mouseY) {
        int s = ShaderPackLayout.CLOSE_SIZE;
        boolean themeHov = ShaderPackLayout.isInside(mouseX, mouseY, lay.themeX, lay.closeY, s, s);
        boolean accentHov = ShaderPackLayout.isInside(mouseX, mouseY, lay.accentX, lay.closeY, s, s);
        boolean closeHov = ShaderPackLayout.isInside(mouseX, mouseY, lay.closeX, lay.closeY, s, s);
        if (themeHov || accentHov || closeHov) {
            graphics.requestCursor(CursorTypes.POINTING_HAND);
        }
        Dx12GlassUi.drawThemeButton(graphics, lay.themeX, lay.closeY, s, themeHov);
        Dx12GlassUi.drawAccentButton(graphics, lay.accentX, lay.closeY, s, accentHov);
        Dx12GlassUi.drawCloseButton(graphics, lay.closeX, lay.closeY, s, closeHov);
    }

    void drawPacks(GuiGraphicsExtractor graphics, Font font, ShaderPackLayout lay,
                   ShaderPackManager manager, List<ShaderPackManager.PackEntry> packs,
                   int mouseX, int mouseY, boolean chinese) {
        int titleY = lay.listY + (ShaderPackLayout.HEADER_HEIGHT - font.lineHeight) / 2 + 1;
        graphics.text(font, chinese ? "光影包" : "Shader Packs",
            lay.listX + ShaderPackLayout.PANEL_PADDING, titleY, this.text, false);

        int rowX = lay.listX + 8;
        int rowW = lay.listW - 16;
        int rowRight = rowX + rowW;

        graphics.enableScissor(lay.listX + 1, lay.packTop, lay.listX + lay.listW - 1, lay.packBottom);
        int y = lay.packTop - lay.packScroll;

        boolean offSelected = manager.activeId().isEmpty();
        this.drawPackRow(graphics, font, lay, 0, chinese ? "关闭（原版）" : "Off (Vanilla)",
            chinese ? "不加载光影" : "No shader pack", rowX, y, rowRight, offSelected, true, mouseX, mouseY);
        y += ShaderPackLayout.PACK_PITCH;

        for (int i = 0; i < packs.size(); i++) {
            ShaderPackManager.PackEntry entry = packs.get(i);
            boolean selected = entry.id().equalsIgnoreCase(manager.activeId());
            String detail = entry.valid()
                ? (entry.passCount() + (chinese ? " pass" : " passes"))
                : (chinese ? "无效" : "Invalid");
            this.drawPackRow(graphics, font, lay, i + 1, entry.name(), detail, rowX, y, rowRight,
                selected, entry.valid(), mouseX, mouseY);
            y += ShaderPackLayout.PACK_PITCH;
        }
        graphics.disableScissor();

        if (packs.isEmpty() && lay.packTop + ShaderPackLayout.PACK_PITCH < lay.packBottom) {
            graphics.text(font, chinese ? "放入 shaderpacks/" : "Add .zip to shaderpacks/",
                rowX + 4, lay.packTop + ShaderPackLayout.PACK_PITCH + 6, this.textMuted, false);
        }

        drawScrollBar(graphics, lay.listX + lay.listW - 6, lay.packTop,
            lay.packBottom - lay.packTop, lay.packScroll, lay.packMaxScroll);
    }

    private void drawPackRow(GuiGraphicsExtractor graphics, Font font, ShaderPackLayout lay,
                             int index, String name, String detail, int x, int y, int rowRight,
                             boolean selected, boolean valid, int mouseX, int mouseY) {
        boolean hovered = valid
            && ShaderPackLayout.isInside(mouseX, mouseY, x, Math.max(y, lay.packTop),
                rowRight - x, ShaderPackLayout.PACK_ROW_HEIGHT)
            && mouseY >= lay.packTop && mouseY < lay.packBottom;
        if (hovered) {
            graphics.requestCursor(CursorTypes.POINTING_HAND);
        }
        Dx12GlassUi.Anim anim = this.packAnims.computeIfAbsent(index, k -> new Dx12GlassUi.Anim());
        float hover = anim.target(hovered ? 1f : 0f, ANIM_FAST);

        int bg = selected
            ? Dx12GlassUi.alphaMul(this.accent, 0.16f + 0.05f * hover)
            : Dx12GlassUi.lerpColor(this.rowBg, this.rowBgHover, hover);
        Dx12GlassUi.roundedRect(graphics, x, y, rowRight - x, ShaderPackLayout.PACK_ROW_HEIGHT,
            ShaderPackLayout.ROW_RADIUS, bg);
        if (selected) {
            Dx12GlassUi.roundedRect(graphics, x + 1, y + 6, 2,
                ShaderPackLayout.PACK_ROW_HEIGHT - 12, 1, this.accent);
        }

        int maxW = rowRight - x - 16;
        int textColor = valid
            ? (selected ? this.text : Dx12GlassUi.lerpColor(this.textDim, this.text, hover))
            : 0xFFF87171;
        graphics.text(font, font.plainSubstrByWidth(name, maxW), x + 8, y + 5, textColor, false);
        graphics.text(font, detail, x + 8, y + 16, selected ? this.accent : this.textMuted, false);
    }

    void drawSettings(GuiGraphicsExtractor graphics, Font font, ShaderPackLayout lay,
                      ShaderPackManager manager, List<ShaderPack.Setting> settings,
                      int mouseX, int mouseY, boolean chinese) {
        ShaderPack pack = manager.activePack();
        int textX = lay.settingsX + ShaderPackLayout.PANEL_PADDING;
        int textW = lay.settingsW - ShaderPackLayout.PANEL_PADDING * 2;
        int headerY = lay.settingsY + (ShaderPackLayout.HEADER_HEIGHT - font.lineHeight) / 2 + 1;
        String header = pack == null
            ? (chinese ? "未启用光影" : "Shaders Disabled")
            : pack.displayName();
        graphics.text(font, header, textX, headerY, this.text, false);

        int y = lay.headerBottom + 6;
        if (pack == null) {
            graphics.text(font,
                chinese ? "在左侧选择一个光影包。" : "Select a shader pack on the left.",
                textX, y, this.textDim, false);
            y += font.lineHeight + 6;
            String error = manager.lastError();
            if (error != null && !error.isEmpty()) {
                for (String line : ShaderPackLayout.wrap(font, error, textW)) {
                    graphics.text(font, line, textX, y, 0xFFF87171, false);
                    y += font.lineHeight + 1;
                }
            }
            return;
        }

        String meta = ShaderPackLayout.metaLine(pack);
        if (!meta.isEmpty()) {
            graphics.text(font, meta, textX, y, this.textMuted, false);
            y += font.lineHeight + 2;
        }
        for (String line : ShaderPackLayout.wrap(font, pack.description(), textW)) {
            graphics.text(font, line, textX, y, this.textDim, false);
            y += font.lineHeight + 1;
        }

        int listTop = lay.settingsTop(font, manager);
        int listBottom = lay.settingsBottom();
        int rowX = lay.settingsX + ShaderPackLayout.PANEL_PADDING;
        int rowRight = lay.settingsX + lay.settingsW - ShaderPackLayout.PANEL_PADDING;

        if (settings.isEmpty()) {
            graphics.text(font, chinese ? "该光影包没有可调选项" : "No configurable options",
                textX, listTop + 6, this.textMuted, false);
            return;
        }

        graphics.enableScissor(lay.settingsX + 1, listTop, lay.settingsX + lay.settingsW - 1, listBottom);
        for (int i = 0; i < settings.size(); i++) {
            int rowY = listTop + i * ShaderPackLayout.SETTING_PITCH - lay.settingScroll;
            if (rowY + ShaderPackLayout.SETTING_ROW_HEIGHT <= listTop || rowY >= listBottom) {
                continue;
            }
            boolean hover = ShaderPackLayout.isInside(mouseX, mouseY, rowX, Math.max(rowY, listTop),
                rowRight - rowX, ShaderPackLayout.SETTING_ROW_HEIGHT)
                && mouseY >= listTop && mouseY < listBottom;
            this.drawSettingRow(graphics, font, settings.get(i), i, rowX, rowY, rowRight, hover);
        }
        graphics.disableScissor();

        drawScrollBar(graphics, lay.settingsX + lay.settingsW - 6, listTop,
            listBottom - listTop, lay.settingScroll, lay.settingMaxScroll);
    }

    private void drawSettingRow(GuiGraphicsExtractor graphics, Font font, ShaderPack.Setting setting,
                                int index, int x, int y, int rowRight, boolean hovered) {
        Dx12GlassUi.Anim anim = this.settingAnims.computeIfAbsent(index, k -> new Dx12GlassUi.Anim());
        float hover = anim.target(hovered ? 1f : 0f, ANIM_FAST);
        Dx12GlassUi.roundedRect(graphics, x, y, rowRight - x, ShaderPackLayout.SETTING_ROW_HEIGHT,
            ShaderPackLayout.ROW_RADIUS, Dx12GlassUi.lerpColor(this.rowBg, this.rowBgHover, hover));
        if (hover > 0.08f) {
            Dx12GlassUi.roundedOutline(graphics, x, y, rowRight - x, ShaderPackLayout.SETTING_ROW_HEIGHT,
                ShaderPackLayout.ROW_RADIUS, Dx12GlassUi.alphaMul(this.border, hover));
        }

        int textY = y + (ShaderPackLayout.SETTING_ROW_HEIGHT - font.lineHeight) / 2 + 1;
        graphics.text(font, setting.name(), x + ShaderPackLayout.CONTROL_RIGHT_PADDING, textY, this.text, false);

        int controlRight = rowRight - ShaderPackLayout.CONTROL_RIGHT_PADDING;
        if (setting.isBoolean()) {
            if (hovered) {
                graphics.requestCursor(CursorTypes.POINTING_HAND);
            }
            this.drawSettingSwitch(graphics, setting, index, controlRight, y, hover);
            return;
        }
        if (hovered) {
            graphics.requestCursor(CursorTypes.RESIZE_EW);
        }
        String value = ShaderPackLayout.formatNumber(setting.numericValue());
        int valueW = font.width(value);
        graphics.text(font, value, controlRight - valueW, textY,
            Dx12GlassUi.lerpColor(this.textDim, this.text, hover), false);

        int sliderX = controlRight - valueW - ShaderPackLayout.VALUE_GAP - ShaderPackLayout.SLIDER_WIDTH;
        int trackY = y + (ShaderPackLayout.SETTING_ROW_HEIGHT - ShaderPackLayout.SLIDER_TRACK_HEIGHT) / 2;
        float frac = Mth.clamp((float) ShaderPackLayout.fraction(setting), 0f, 1f);
        Dx12GlassUi.roundedRect(graphics, sliderX, trackY, ShaderPackLayout.SLIDER_WIDTH,
            ShaderPackLayout.SLIDER_TRACK_HEIGHT, 1, Dx12GlassUi.onSurface(0.16f + 0.10f * hover));

        int thumbCX = sliderX + Math.round(frac * ShaderPackLayout.SLIDER_WIDTH);
        int fillW = thumbCX - sliderX;
        if (fillW > 0) {
            Dx12GlassUi.roundedRect(graphics, sliderX, trackY, fillW,
                ShaderPackLayout.SLIDER_TRACK_HEIGHT, 1,
                Dx12GlassUi.lerpColor(Dx12GlassUi.alphaMul(this.accent, 0.85f), this.accent, hover));
        }
        Dx12GlassUi.drawDisc(graphics, thumbCX, y + ShaderPackLayout.SETTING_ROW_HEIGHT / 2,
            5, 0xFFFFFFFF);
    }

    private void drawSettingSwitch(GuiGraphicsExtractor graphics, ShaderPack.Setting setting,
                                   int index, int controlRight, int rowY, float hover) {
        boolean checked = setting.numericValue() != 0.0f;
        Dx12GlassUi.Anim anim = this.settingSwitchAnims.computeIfAbsent(index, k -> new Dx12GlassUi.Anim());
        float t = anim.target(checked ? 1f : 0f, ANIM_FAST);
        int sw = ShaderPackLayout.SWITCH_WIDTH;
        int sh = ShaderPackLayout.SWITCH_HEIGHT;
        int x = controlRight - sw;
        int y = rowY + (ShaderPackLayout.SETTING_ROW_HEIGHT - sh) / 2;
        Dx12GlassUi.roundedRect(graphics, x, y, sw, sh, sh / 2,
            Dx12GlassUi.lerpColor(Dx12GlassUi.onSurface(0.16f + 0.06f * hover), this.accent, t));
        int knob = sh - 4;
        int travel = sw - knob - 4;
        Dx12GlassUi.drawDisc(graphics, x + 2 + Math.round(t * travel) + knob / 2, y + sh / 2,
            knob / 2, 0xFFFFFFFF);
    }

    void drawFooter(GuiGraphicsExtractor graphics, Font font, ShaderPackLayout lay,
                    ShaderPackManager manager, int mouseX, int mouseY, boolean chinese) {
        boolean enabled = manager.isEnabled();
        String label = chinese ? (enabled ? "启用光影：开" : "启用光影：关")
            : (enabled ? "Shaders: ON" : "Shaders: OFF");
        boolean enHov = ShaderPackLayout.isInside(mouseX, mouseY, lay.enabledX, lay.enabledY,
            lay.enabledW, lay.enabledH);
        if (enHov) {
            graphics.requestCursor(CursorTypes.POINTING_HAND);
        }
        float hover = this.enabledAnim.target(enHov ? 1f : 0f, ANIM_FAST);
        this.drawButton(graphics, font, label, lay.enabledX, lay.enabledY, lay.enabledW, lay.enabledH,
            enabled || hover > 0.05f, hover, enabled);

        this.drawFooterBtn(graphics, font, this.reloadAnim, chinese ? "重新加载" : "Reload",
            lay.reloadX, lay.reloadY, lay.reloadW, lay.reloadH, mouseX, mouseY, false);
        this.drawFooterBtn(graphics, font, this.folderAnim, chinese ? "打开文件夹" : "Folder",
            lay.folderX, lay.folderY, lay.folderW, lay.folderH, mouseX, mouseY, false);
        this.drawFooterBtn(graphics, font, this.doneAnim, CommonComponents.GUI_DONE.getString(),
            lay.doneX, lay.doneY, lay.doneW, lay.doneH, mouseX, mouseY, true);
    }

    private void drawFooterBtn(GuiGraphicsExtractor graphics, Font font, Dx12GlassUi.Anim anim,
                               String label, int x, int y, int w, int h,
                               int mouseX, int mouseY, boolean primary) {
        boolean hov = ShaderPackLayout.isInside(mouseX, mouseY, x, y, w, h);
        if (hov) {
            graphics.requestCursor(CursorTypes.POINTING_HAND);
        }
        float hover = anim.target(hov ? 1f : 0f, ANIM_FAST);
        this.drawButton(graphics, font, label, x, y, w, h, primary, hover, primary);
    }

    private void drawButton(GuiGraphicsExtractor graphics, Font font, String label, int x, int y,
                            int w, int h, boolean tinted, float hover, boolean solidAccent) {
        int r = h / 2;
        if (solidAccent) {
            int bg = Dx12GlassUi.lerpColor(Dx12GlassUi.alphaMul(this.accent, 0.88f), this.accent, hover);
            Dx12GlassUi.roundedRect(graphics, x, y, w, h, r, bg);
            graphics.text(font, label, x + (w - font.width(label)) / 2,
                y + (h - font.lineHeight) / 2 + 1, this.onAccent, false);
            return;
        }
        Dx12GlassUi.roundedRect(graphics, x, y, w, h, r, Dx12GlassUi.onSurface(0.06f + 0.08f * hover));
        Dx12GlassUi.roundedOutline(graphics, x, y, w, h, r,
            Dx12GlassUi.lerpColor(this.border, Dx12GlassUi.alphaMul(this.accent, 0.55f), hover));
        graphics.text(font, label, x + (w - font.width(label)) / 2,
            y + (h - font.lineHeight) / 2 + 1,
            tinted ? Dx12GlassUi.lerpColor(this.textDim, this.text, hover) : this.textDim, false);
    }

    private static void drawScrollBar(GuiGraphicsExtractor graphics, int barX, int barTop,
                                      int barHeight, int scroll, int maxScroll) {
        if (maxScroll <= 0 || barHeight <= 0) {
            return;
        }
        Dx12GlassUi.roundedRect(graphics, barX, barTop, 3, barHeight, 1, Dx12GlassUi.onSurface(0.08f));
        int thumbHeight = Math.max(18, barHeight * barHeight / (barHeight + maxScroll));
        int thumbY = barTop + (barHeight - thumbHeight) * scroll / maxScroll;
        Dx12GlassUi.roundedRect(graphics, barX, thumbY, 3, thumbHeight, 1, Dx12GlassUi.onSurface(0.32f));
    }
}
