package com.xgdt.dx12.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * Unified compact floating-window layout metrics and geometry helpers for
 * {@link Dx12VideoSettingsScreen}.
 */
final class VideoSettingsLayout {
    static final int MARGIN = 14;
    static final int PANEL_RADIUS = 10;
    static final int PANEL_PAD = 12;

    static final int BRAND_HEIGHT = 34;
    static final int HEADER_HEIGHT = 34;
    static final int FOOTER_HEIGHT = 32;

    static final int NAV_ITEM_HEIGHT = 20;
    static final int NAV_ITEM_GAP = 2;
    static final int NAV_GROUP_GAP = 9;
    static final int NAV_RADIUS = 5;

    static final int SECTION_HEIGHT = 18;
    static final int ROW_HEIGHT = 24;
    static final int ROW_GAP = 3;
    static final int ROW_PITCH = ROW_HEIGHT + ROW_GAP;
    static final int ROW_RADIUS = 6;
    static final int ROW_PAD_X = 9;

    static final int SLIDER_WIDTH = 82;
    static final int SLIDER_TRACK_HEIGHT = 3;
    static final int SLIDER_THUMB_SIZE = 10;
    static final int SLIDER_VALUE_W = 58;
    static final int VALUE_GAP = 7;

    static final int SWITCH_WIDTH = 28;
    static final int SWITCH_HEIGHT = 15;
    static final int CHIP_HEIGHT = 17;

    static final int BUTTON_HEIGHT = 20;
    static final int ICON_BTN_SIZE = 20;
    static final int SEARCH_HEIGHT = 20;

    int winX, winY, winW, winH;
    int navX, navY, navW, navH;
    int contentX, contentY, contentW, contentH;
    int headerBottom;
    int footerTop;
    int listLeft, listRight, listBottom;

    int searchX, searchY, searchW, searchH;
    int searchClearX, searchClearY, searchClearSize;
    int themeX, accentX, closeX, iconBtnY;

    int shaderButtonX, shaderButtonY, shaderButtonW, shaderButtonH;
    int applyX, applyY, applyW, applyH;
    int doneX, doneY, doneW, doneH;

    void compute(int width, int height, Font font) {
        this.winW = Math.min(Dx12GlassUi.DESIGN_WIDTH, Math.max(300, width - 2 * MARGIN));
        this.winH = Math.min(Dx12GlassUi.DESIGN_HEIGHT, Math.max(200, height - 2 * MARGIN));
        this.winX = (width - this.winW) / 2;
        this.winY = (height - this.winH) / 2;

        this.navW = Mth.clamp(this.winW / 5, 112, 134);
        this.navX = this.winX;
        this.navY = this.winY;
        this.navH = this.winH;

        this.contentX = this.winX + this.navW;
        this.contentY = this.winY;
        this.contentW = this.winW - this.navW;
        this.contentH = this.winH;

        this.headerBottom = this.contentY + HEADER_HEIGHT;
        this.footerTop = this.contentY + this.contentH - FOOTER_HEIGHT;
        this.listLeft = this.contentX + PANEL_PAD;
        this.listRight = this.contentX + this.contentW - PANEL_PAD;
        this.listBottom = this.footerTop - 4;

        // Top-right header controls: [search pill] [theme] [accent] [close]
        int btnGap = 4;
        this.iconBtnY = this.contentY + (HEADER_HEIGHT - ICON_BTN_SIZE) / 2;
        this.closeX = this.contentX + this.contentW - PANEL_PAD - ICON_BTN_SIZE;
        this.accentX = this.closeX - btnGap - ICON_BTN_SIZE;
        this.themeX = this.accentX - btnGap - ICON_BTN_SIZE;

        this.searchH = SEARCH_HEIGHT;
        this.searchW = Mth.clamp(this.contentW / 3, 108, 168);
        this.searchX = this.themeX - 8 - this.searchW;
        this.searchY = this.contentY + (HEADER_HEIGHT - SEARCH_HEIGHT) / 2;
        this.searchClearSize = 14;
        this.searchClearX = this.searchX + this.searchW - this.searchClearSize - 3;
        this.searchClearY = this.searchY + (SEARCH_HEIGHT - this.searchClearSize) / 2;

        // Footer buttons
        this.applyH = BUTTON_HEIGHT;
        this.doneH = BUTTON_HEIGHT;
        this.applyW = Math.max(48, font.width("Apply") + 22);
        this.doneW = Math.max(48, font.width(CommonComponents.GUI_DONE) + 22);
        this.doneX = this.contentX + this.contentW - PANEL_PAD - this.doneW;
        this.doneY = this.footerTop + (FOOTER_HEIGHT - this.doneH) / 2;
        this.applyX = this.doneX - 6 - this.applyW;
        this.applyY = this.doneY;

        this.shaderButtonW = Math.min(200, this.contentW - 40);
        this.shaderButtonH = BUTTON_HEIGHT + 2;
        this.shaderButtonX = this.contentX + (this.contentW - this.shaderButtonW) / 2;
        this.shaderButtonY = this.headerBottom + 46;
    }

    /** Computes the top Y coordinate of each sidebar category (with group spacing). */
    int navItemY(Category target) {
        int y = this.navY + BRAND_HEIGHT + 4;
        int prevGroup = -1;
        for (Category cat : Category.values()) {
            int g = cat.group();
            if (prevGroup != -1 && g != prevGroup) {
                y += NAV_GROUP_GAP;
            }
            if (cat == target) {
                return y;
            }
            y += NAV_ITEM_HEIGHT + NAV_ITEM_GAP;
            prevGroup = g;
        }
        return y;
    }

    /** Right-side thin rounded scrollbar shared by settings list and DX support page. */
    void drawScrollBar(GuiGraphicsExtractor graphics, int barTop, int scroll, int maxScroll) {
        if (maxScroll <= 0) {
            return;
        }
        int barW = 3;
        int barX = this.contentX + this.contentW - 6;
        int barHeight = Math.max(10, this.listBottom - barTop);
        Dx12GlassUi.roundedRect(graphics, barX, barTop, barW, barHeight, 1,
            Dx12GlassUi.onSurface(0.08f));
        int thumbHeight = Math.max(18, barHeight * barHeight / (barHeight + maxScroll));
        int thumbY = barTop + (barHeight - thumbHeight) * scroll / maxScroll;
        Dx12GlassUi.roundedRect(graphics, barX, thumbY, barW, thumbHeight, 1,
            Dx12GlassUi.onSurface(0.32f));
    }

    /** Unified floating window with diffused shadow, darker sidebar rail, and hairline border. */
    void drawWindow(GuiGraphicsExtractor graphics, VideoSettingsPalette pal) {
        GlassUiDraw.drawSplitRoundedWindow(graphics, this.winX, this.winY, this.winW, this.winH,
            this.contentX, PANEL_RADIUS, pal.navBg, pal.panelBg, pal.border, pal.shadow);
        graphics.fill(this.contentX, this.winY + 1, this.contentX + 1,
            this.winY + this.winH - 1, pal.divider);
        graphics.fill(this.contentX + 1, this.headerBottom, this.winX + this.winW - 1,
            this.headerBottom + 1, pal.divider);
        graphics.fill(this.contentX + 1, this.footerTop, this.winX + this.winW - 1,
            this.footerTop + 1, pal.divider);
    }

    /** Kept for compatibility with any caller wanting a standalone glass card panel. */
    static void drawGlassPanel(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                               int topColor, int bottomColor, int shadow) {
        Dx12GlassUi.drawPanelShadow(graphics, x, y, w, h, PANEL_RADIUS, 10, 4, shadow);
        Dx12GlassUi.roundedRect(graphics, x, y, w, h, PANEL_RADIUS,
            Dx12GlassUi.lerpColor(topColor, bottomColor, 0.45f));
        Dx12GlassUi.roundedOutline(graphics, x, y, w, h, PANEL_RADIUS, Dx12GlassUi.border());
    }

    static boolean isInside(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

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
        return lines.isEmpty() ? List.of("") : lines;
    }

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

    static Component backendLabel() {
        String name = RenderSystem.getDevice().getDeviceInfo().backendName();
        return Component.literal("DX12".equals(name) ? "DirectX 12" : name);
    }
}
