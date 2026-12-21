package com.xgdt.dx12.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * 视频设置界面的布局常量、几何计算与通用绘制/文本辅助方法。
 */
final class VideoSettingsLayout {
    // ---- 尺寸（玻璃拟态：大圆角 + 充足留白）----
    static final int MARGIN = 12;
    static final int PANEL_GAP = 10;
    static final int PANEL_RADIUS = 20;
    static final int PANEL_PADDING = 16;
    static final int NAV_ITEM_HEIGHT = 32;
    static final int NAV_ITEM_GAP = 6;
    static final int ROW_HEIGHT = 34;
    static final int ROW_GAP = 8;
    static final int ROW_PITCH = ROW_HEIGHT + ROW_GAP;
    static final int ROW_RADIUS = 16;
    static final int CONTROL_RIGHT_PADDING = 14;
    static final int HEADER_HEIGHT = 46;
    static final int SLIDER_WIDTH = 96;
    static final int SLIDER_TRACK_HEIGHT = 6;
    static final int SLIDER_THUMB_SIZE = 16;
    static final int VALUE_GAP = 10;
    static final int SWITCH_WIDTH = 40;
    static final int SWITCH_HEIGHT = 22;
    static final int BUTTON_HEIGHT = 34;
    static final int CLOSE_SIZE = 30;
    static final int SEARCH_HEIGHT = 30;

    int navX;
    int navY;
    int navW;
    int navH;

    int contentX;
    int contentY;
    int contentW;
    int contentH;
    /** 列表可视区域底边（页脚按钮上方），绘制与命中测试共用。 */
    int listBottom;

    int searchX;
    int searchY;
    int searchW;
    int searchH;

    int closeX;
    int closeY;
    /** 右上角主题切换 / 强调色按钮（与关闭按钮同一行）。 */
    int themeX;
    int accentX;

    int shaderButtonX;
    int shaderButtonY;
    int shaderButtonW;
    int shaderButtonH;

    int applyX;
    int applyY;
    int applyW;
    int applyH;
    int doneX;
    int doneY;
    int doneW;
    int doneH;

    void compute(int width, int height, Font font) {
        // 固定设计尺寸 1787x895：屏幕更小时才收缩，并整体居中，不再贴边铺满。
        int panelW = Math.min(Dx12GlassUi.DESIGN_WIDTH, Math.max(2, width - 2 * MARGIN));
        int panelH = Math.min(Dx12GlassUi.DESIGN_HEIGHT, Math.max(2, height - 2 * MARGIN));
        int panelX = (width - panelW) / 2;
        int panelY = (height - panelH) / 2;

        this.navW = Mth.clamp(panelW / 6, 140, 200);
        this.navX = panelX;
        this.navY = panelY;
        this.navH = panelH;

        this.searchX = this.navX + PANEL_PADDING;
        this.searchW = Math.max(60, this.navW - 2 * PANEL_PADDING);
        this.searchH = SEARCH_HEIGHT;
        this.searchY = this.navY + PANEL_PADDING;

        this.contentX = this.navX + this.navW + PANEL_GAP;
        this.contentY = panelY;
        this.contentW = Math.max(160, panelW - this.navW - PANEL_GAP);
        this.contentH = panelH;
        this.listBottom = this.contentY + this.contentH - PANEL_PADDING - BUTTON_HEIGHT - 14;

        this.closeX = this.contentX + this.contentW - PANEL_PADDING - CLOSE_SIZE;
        this.closeY = this.contentY + PANEL_PADDING - 4;
        this.accentX = this.closeX - CLOSE_SIZE - 8;
        this.themeX = this.accentX - CLOSE_SIZE - 8;

        this.applyH = BUTTON_HEIGHT;
        this.doneH = BUTTON_HEIGHT;
        this.applyW = font.width("Apply") + 36;
        this.doneW = font.width(CommonComponents.GUI_DONE) + 36;
        this.doneX = this.contentX + this.contentW - PANEL_PADDING - this.doneW;
        this.doneY = this.contentY + this.contentH - PANEL_PADDING - this.doneH;
        this.applyX = this.doneX - PANEL_GAP - this.applyW;
        this.applyY = this.doneY;

        this.shaderButtonW = Math.min(240, this.contentW - 48);
        this.shaderButtonH = BUTTON_HEIGHT;
        this.shaderButtonX = this.contentX + (this.contentW - this.shaderButtonW) / 2;
        this.shaderButtonY = this.contentY + 78;
    }

    /** 导航第一项的绘制/命中起点（搜索框下方留白 14px）。 */
    int navItemTop() {
        return this.searchY + this.searchH + 14;
    }

    /** 右侧竖直滚动条（选项列表与 DX 支持页共用）：圆角轨道 + 圆角滑块。 */
    void drawScrollBar(GuiGraphicsExtractor graphics, int barTop, int scroll, int maxScroll) {
        if (maxScroll <= 0) {
            return;
        }
        int barW = 6;
        int barX = this.contentX + this.contentW - barW - 6;
        int barHeight = Math.max(10, this.listBottom - barTop);
        Dx12GlassUi.roundedRect(graphics, barX, barTop, barW, barHeight, barW / 2,
            Dx12GlassUi.onSurface(0.12f));
        int thumbHeight = Math.max(24, barHeight * barHeight / (barHeight + maxScroll));
        int thumbY = barTop + (barHeight - thumbHeight) * scroll / maxScroll;
        Dx12GlassUi.roundedRect(graphics, barX, thumbY, barW, thumbHeight, barW / 2,
            Dx12GlassUi.onSurface(0.6f));
    }

    /** 一块带柔和投影的玻璃面板（顶部到自身底部的半透明渐变）。 */
    static void drawGlassPanel(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                               int topColor, int bottomColor, int shadow) {
        Dx12GlassUi.roundedRect(graphics, x - 2, y + 6, w + 4, h, PANEL_RADIUS + 4, shadow);
        Dx12GlassUi.roundedGradient(graphics, x, y, w, h, PANEL_RADIUS, topColor, bottomColor);
    }

    static boolean isInside(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    /** 按像素宽度折行；中文按字符断行，英文优先在空格处断行。 */
    static List<String> wrapText(Font font, String text, int maxWidth) {
        List<String> lines = new ArrayList<>();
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
        return lines.isEmpty() ? List.of("") : lines;
    }

    /** 去掉原版控件文本里的 "选项名: " 前缀。 */
    static String stripCaption(String message, String caption) {
        if (message.equals(caption)) {
            return "";
        }
        if (message.startsWith(caption)) {
            String rest = message.substring(caption.length()).stripLeading();
            if (rest.startsWith(":") || rest.startsWith("：")) {
                rest = rest.substring(1).stripLeading();
            }
            return rest;
        }
        return message;
    }

    /** 当前实际后端名（DX12 显示为 DirectX 12）。 */
    static Component backendLabel() {
        String name = RenderSystem.getDevice().getDeviceInfo().backendName();
        return Component.literal("DX12".equals(name) ? "DirectX 12" : name);
    }
}
