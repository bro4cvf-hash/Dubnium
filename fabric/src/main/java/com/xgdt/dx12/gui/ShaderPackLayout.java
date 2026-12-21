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
 * 光影包设置界面的布局常量、几何计算与纯文本/数值辅助方法。
 */
final class ShaderPackLayout {
    // ---- 尺寸（玻璃拟态：大圆角 + 充足留白）----
    static final int MARGIN = 12;
    static final int PANEL_GAP = 10;
    static final int PANEL_RADIUS = 20;
    static final int PANEL_PADDING = 16;
    static final int ROW_RADIUS = 16;
    static final int PACK_ROW_HEIGHT = 40;
    static final int ROW_GAP = 8;
    static final int PACK_PITCH = PACK_ROW_HEIGHT + ROW_GAP;
    static final int SETTING_ROW_HEIGHT = 34;
    static final int SETTING_PITCH = SETTING_ROW_HEIGHT + ROW_GAP;
    static final int CONTROL_RIGHT_PADDING = 14;
    static final int SLIDER_WIDTH = 96;
    static final int SLIDER_TRACK_HEIGHT = 6;
    static final int SLIDER_THUMB_SIZE = 16;
    static final int VALUE_GAP = 10;
    static final int SWITCH_WIDTH = 40;
    static final int SWITCH_HEIGHT = 22;
    static final int BUTTON_HEIGHT = 34;
    static final int CLOSE_SIZE = 30;

    int listX;
    int listY;
    int listW;
    int listH;
    int packTop;
    int packBottom;
    int settingsX;
    int settingsY;
    int settingsW;
    int settingsH;

    int closeX;
    int closeY;
    int themeX;
    int accentX;

    int enabledX;
    int enabledY;
    int enabledW;
    int enabledH;
    int reloadX;
    int reloadY;
    int reloadW;
    int reloadH;
    int folderX;
    int folderY;
    int folderW;
    int folderH;
    int doneX;
    int doneY;
    int doneW;
    int doneH;

    int packScroll;
    int packMaxScroll;
    int settingScroll;
    int settingMaxScroll;

    void compute(int width, int height, Font font, ShaderPackManager manager,
                 List<ShaderPackManager.PackEntry> packs, List<ShaderPack.Setting> settings,
                 boolean chinese) {
        // 固定设计尺寸 1787x895：屏幕更小时才收缩，并整体居中，不再贴边铺满。
        int panelW = Math.min(Dx12GlassUi.DESIGN_WIDTH, Math.max(2, width - 2 * MARGIN));
        int panelH = Math.min(Dx12GlassUi.DESIGN_HEIGHT, Math.max(2, height - 2 * MARGIN));
        int panelX = (width - panelW) / 2;
        int panelY = (height - panelH) / 2;

        this.listW = Mth.clamp(panelW / 4, 200, 300);
        this.listX = panelX;
        this.listY = panelY;
        this.listH = panelH;

        this.settingsX = this.listX + this.listW + PANEL_GAP;
        this.settingsY = panelY;
        this.settingsW = Math.max(200, panelW - this.listW - PANEL_GAP);
        this.settingsH = panelH;

        this.packTop = this.listY + PANEL_PADDING + 24;
        this.packBottom = this.listY + this.listH - PANEL_PADDING;

        this.closeX = this.settingsX + this.settingsW - PANEL_PADDING - CLOSE_SIZE;
        this.closeY = this.settingsY + PANEL_PADDING - 4;
        this.accentX = this.closeX - CLOSE_SIZE - 8;
        this.themeX = this.accentX - CLOSE_SIZE - 8;

        this.enabledH = BUTTON_HEIGHT;
        this.enabledY = this.settingsY + this.settingsH - PANEL_PADDING - BUTTON_HEIGHT;
        this.enabledX = this.settingsX + PANEL_PADDING;
        this.enabledW = font.width(chinese ? "启用光影：开" : "Shaders: ON") + 36;

        this.doneW = font.width(CommonComponents.GUI_DONE) + 36;
        this.doneX = this.settingsX + this.settingsW - PANEL_PADDING - this.doneW;
        this.doneY = this.enabledY;
        this.doneH = BUTTON_HEIGHT;
        this.folderW = font.width(chinese ? "打开文件夹" : "Open Folder") + 36;
        this.folderX = this.doneX - PANEL_GAP - this.folderW;
        this.folderY = this.enabledY;
        this.folderH = BUTTON_HEIGHT;
        this.reloadW = font.width(chinese ? "重新加载" : "Reload") + 36;
        this.reloadX = this.folderX - PANEL_GAP - this.reloadW;
        this.reloadY = this.enabledY;
        this.reloadH = BUTTON_HEIGHT;

        int packVisible = Math.max(0, this.packBottom - this.packTop);
        this.packMaxScroll = Math.max(0,
            (packs.size() + 1) * PACK_PITCH - ROW_GAP - packVisible);
        this.packScroll = Mth.clamp(this.packScroll, 0, this.packMaxScroll);

        int top = this.settingsTop(font, manager);
        int settingVisible = Math.max(0, this.enabledY - 14 - top);
        this.settingMaxScroll = Math.max(0,
            settings.size() * SETTING_PITCH - ROW_GAP - settingVisible);
        this.settingScroll = Mth.clamp(this.settingScroll, 0, this.settingMaxScroll);
    }

    /** 右侧设置列表的起点（标题 / 作者 / 描述之下）；绘制与命中共用。 */
    int settingsTop(Font font, ShaderPackManager manager) {
        ShaderPack pack = manager.activePack();
        int y = this.settingsY + PANEL_PADDING + font.lineHeight + 4;
        if (pack == null) {
            y += font.lineHeight + 6;
            String error = manager.lastError();
            if (error != null && !error.isEmpty()) {
                y += wrap(font, error, this.settingsW - PANEL_PADDING * 2).size()
                    * (font.lineHeight + 1);
            }
            return Math.min(y + 8, this.settingsY + this.settingsH);
        }
        String meta = metaLine(pack);
        if (!meta.isEmpty()) {
            y += font.lineHeight + 2;
        }
        y += wrap(font, pack.description(), this.settingsW - PANEL_PADDING * 2).size()
            * (font.lineHeight + 1);
        return Math.min(y + 10, this.settingsY + this.settingsH);
    }

    /** 设置列表底边（底部按钮上方留白 14px）。 */
    int settingsBottom() {
        return this.enabledY - 14;
    }

    static String metaLine(ShaderPack pack) {
        if (pack.author().isEmpty()) {
            return pack.version();
        }
        return pack.author() + (pack.version().isEmpty() ? "" : "  ·  " + pack.version());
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

    /** 按像素宽度折行；中文按字符断行，英文优先在空格处断行。 */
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
                    String head = line.substring(0, lastSpace);
                    String tail = line.substring(lastSpace + 1);
                    lines.add(head);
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
