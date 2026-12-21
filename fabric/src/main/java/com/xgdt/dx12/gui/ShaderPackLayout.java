package com.xgdt.dx12.gui;

import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.util.Mth;

/**
 * Compact unified floating-window layout metrics for {@link Dx12ShaderPackScreen}.
 */
final class ShaderPackLayout {
    static final int MARGIN = 14;
    static final int PANEL_RADIUS = 10;
    static final int PANEL_PADDING = 12;
    static final int ROW_RADIUS = 6;
    static final int PACK_ROW_HEIGHT = 28;
    static final int ROW_GAP = 3;
    static final int PACK_PITCH = PACK_ROW_HEIGHT + ROW_GAP;
    static final int SETTING_ROW_HEIGHT = 24;
    static final int SETTING_PITCH = SETTING_ROW_HEIGHT + ROW_GAP;
    static final int CONTROL_RIGHT_PADDING = 9;
    static final int SLIDER_WIDTH = 82;
    static final int SLIDER_TRACK_HEIGHT = 3;
    static final int SLIDER_THUMB_SIZE = 10;
    static final int VALUE_GAP = 7;
    static final int SWITCH_WIDTH = 28;
    static final int SWITCH_HEIGHT = 15;
    static final int BUTTON_HEIGHT = 20;
    static final int CLOSE_SIZE = 20;
    static final int HEADER_HEIGHT = 34;
    static final int FOOTER_HEIGHT = 32;

    int winX, winY, winW, winH;
    int listX, listY, listW, listH;
    int packTop, packBottom;
    int settingsX, settingsY, settingsW, settingsH;
    int headerBottom, footerTop;

    int closeX, closeY, themeX, accentX;
    int enabledX, enabledY, enabledW, enabledH;
    int reloadX, reloadY, reloadW, reloadH;
    int folderX, folderY, folderW, folderH;
    int doneX, doneY, doneW, doneH;

    int packScroll, packMaxScroll;
    int settingScroll, settingMaxScroll;

    void compute(int width, int height, Font font, ShaderPackManager manager,
                 List<ShaderPackManager.PackEntry> packs, List<ShaderPack.Setting> settings,
                 boolean chinese) {
        this.winW = Math.min(Dx12GlassUi.DESIGN_WIDTH, Math.max(300, width - 2 * MARGIN));
        this.winH = Math.min(Dx12GlassUi.DESIGN_HEIGHT, Math.max(200, height - 2 * MARGIN));
        this.winX = (width - this.winW) / 2;
        this.winY = (height - this.winH) / 2;

        this.listW = Mth.clamp(this.winW / 4, 140, 180);
        this.listX = this.winX;
        this.listY = this.winY;
        this.listH = this.winH;

        this.settingsX = this.listX + this.listW;
        this.settingsY = this.winY;
        this.settingsW = this.winW - this.listW;
        this.settingsH = this.winH;

        this.headerBottom = this.settingsY + HEADER_HEIGHT;
        this.footerTop = this.settingsY + this.settingsH - FOOTER_HEIGHT;
        this.packTop = this.listY + HEADER_HEIGHT + 6;
        this.packBottom = this.listY + this.listH - PANEL_PADDING;

        int gap = 4;
        this.closeY = this.settingsY + (HEADER_HEIGHT - CLOSE_SIZE) / 2;
        this.closeX = this.settingsX + this.settingsW - PANEL_PADDING - CLOSE_SIZE;
        this.accentX = this.closeX - gap - CLOSE_SIZE;
        this.themeX = this.accentX - gap - CLOSE_SIZE;

        this.enabledH = BUTTON_HEIGHT;
        this.enabledY = this.footerTop + (FOOTER_HEIGHT - BUTTON_HEIGHT) / 2;
        this.enabledX = this.settingsX + PANEL_PADDING;
        this.enabledW = font.width(chinese ? "启用光影：开" : "Shaders: ON") + 18;

        this.doneW = Math.max(46, font.width(CommonComponents.GUI_DONE) + 20);
        this.doneX = this.settingsX + this.settingsW - PANEL_PADDING - this.doneW;
        this.doneY = this.enabledY;
        this.doneH = BUTTON_HEIGHT;
        this.folderW = font.width(chinese ? "打开文件夹" : "Folder") + 18;
        this.folderX = this.doneX - 5 - this.folderW;
        this.folderY = this.enabledY;
        this.folderH = BUTTON_HEIGHT;
        this.reloadW = font.width(chinese ? "重新加载" : "Reload") + 18;
        this.reloadX = this.folderX - 5 - this.reloadW;
        this.reloadY = this.enabledY;
        this.reloadH = BUTTON_HEIGHT;

        int packVisible = Math.max(0, this.packBottom - this.packTop);
        this.packMaxScroll = Math.max(0, (packs.size() + 1) * PACK_PITCH - ROW_GAP - packVisible);
        this.packScroll = Mth.clamp(this.packScroll, 0, this.packMaxScroll);

        int top = this.settingsTop(font, manager);
        int settingVisible = Math.max(0, this.settingsBottom() - top);
        this.settingMaxScroll = Math.max(0, settings.size() * SETTING_PITCH - ROW_GAP - settingVisible);
        this.settingScroll = Mth.clamp(this.settingScroll, 0, this.settingMaxScroll);
    }

    int settingsTop(Font font, ShaderPackManager manager) {
        ShaderPack pack = manager.activePack();
        int y = this.headerBottom + 6;
        if (pack == null) {
            y += font.lineHeight + 6;
            String error = manager.lastError();
            if (error != null && !error.isEmpty()) {
                y += wrap(font, error, this.settingsW - PANEL_PADDING * 2).size()
                    * (font.lineHeight + 1);
            }
            return Math.min(y + 6, this.footerTop);
        }
        String meta = metaLine(pack);
        if (!meta.isEmpty()) {
            y += font.lineHeight + 2;
        }
        y += wrap(font, pack.description(), this.settingsW - PANEL_PADDING * 2).size()
            * (font.lineHeight + 1);
        return Math.min(y + 6, this.footerTop);
    }

    int settingsBottom() {
        return this.footerTop - 4;
    }

    static String metaLine(ShaderPack pack) {
        if (pack.author().isEmpty()) {
            return pack.version();
        }
        return pack.author() + (pack.version().isEmpty() ? "" : " · " + pack.version());
    }

    static double fraction(ShaderPack.Setting setting) {
        if (setting.max() <= setting.min()) {
            return 0.0;
        }
        return Mth.clamp((setting.numericValue() - setting.min())
            / (setting.max() - setting.min()), 0.0, 1.0);
    }

    static String formatNumber(float value) {
        if (Math.abs(value - Math.round(value)) < 0.001f) {
            return Integer.toString(Math.round(value));
        }
        return String.format(Locale.ROOT, "%.2f", value);
    }

    static boolean isInside(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    static List<String> wrap(Font font, String text, int maxWidth) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return lines;
        }
        StringBuilder line = new StringBuilder();
        int lastSpace = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            line.append(c);
            if (c == ' ') {
                lastSpace = line.length() - 1;
            }
            if (line.length() > 1 && font.width(line.toString()) > maxWidth) {
                if (lastSpace > 0) {
                    lines.add(line.substring(0, lastSpace));
                    String tail = line.substring(lastSpace + 1);
                    line.setLength(0);
                    line.append(tail);
                    lastSpace = tail.indexOf(' ');
                } else {
                    line.deleteCharAt(line.length() - 1);
                    lines.add(line.toString());
                    line.setLength(0);
                    line.append(c);
                }
            }
        }
        if (!line.isEmpty()) {
            lines.add(line.toString());
        }
        return lines;
    }
}
