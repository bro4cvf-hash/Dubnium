package com.xgdt.dx12.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * Sodium-style flat layout geometry: top search bar + close button, left page rail,
 * center option column with fixed mod/page headers, and stacked right-edge action buttons.
 */
final class VideoSettingsLayout {
    static final int MARGIN = 6;
    static final int GAP = 5;

    static final int TOP_BAR_H = 20;
    static final int CLOSE_SIZE = 20;

    static final int PAGE_LIST_W = 125;
    static final int ROW_H = 18;
    static final int SECTION_H = 16;
    static final int GROUP_GAP = 3;
    static final int PAGE_HEADER_GAP = 5;
    static final int ROW_PAD_X = 6;

    static final int NAV_GROUP_GAP = 4;
    static final int NAV_BAR_W = 3;

    static final int SLIDER_W = 90;
    static final int SLIDER_H = 10;
    static final int VALUE_GAP = 6;
    static final int TICKBOX_SIZE = 10;

    static final int BUTTON_W = 65;
    static final int BUTTON_H = 20;
    static final int SCROLLBAR_W = 5;

    // Top bar
    int searchX, searchY, searchW, searchH;
    int searchClearX, searchClearY, searchClearSize;
    int closeX, closeY;

    // Sidebar
    int navX, navY, navW, navH;
    int navItemH;

    // Content column
    int contentX, contentY, contentW, contentH;
    int modHeaderY, pageHeaderY, headerBottom;
    int listLeft, listRight, listBottom;

    // Right-edge action buttons (stacked bottom-up: Done, Apply, Undo)
    int doneX, doneY, doneW, doneH;
    int applyX, applyY, applyW, applyH;
    int undoX, undoY, undoW, undoH;

    // Shader page button
    int shaderButtonX, shaderButtonY, shaderButtonW, shaderButtonH;

    void compute(int width, int height, Font font) {
        int topY = MARGIN;
        this.closeX = width - MARGIN - CLOSE_SIZE;
        this.closeY = topY;

        this.searchX = MARGIN;
        this.searchY = topY;
        this.searchH = TOP_BAR_H;
        this.searchW = Math.max(100, this.closeX - GAP - this.searchX);
        this.searchClearSize = 14;
        this.searchClearX = this.searchX + this.searchW - this.searchClearSize - 3;
        this.searchClearY = this.searchY + (this.searchH - this.searchClearSize) / 2;

        // Sidebar directly below top bar
        this.navX = MARGIN;
        this.navY = topY + TOP_BAR_H + GAP;
        this.navW = Math.min(PAGE_LIST_W, Math.max(96, width / 4));
        this.navH = Math.max(80, height - this.navY - MARGIN);
        int groupBreaks = countNavGroupBreaks();
        int totalEntries = Category.values().length + 1;
        this.navItemH = Mth.clamp(
            (this.navH - groupBreaks * NAV_GROUP_GAP) / totalEntries, 13, ROW_H);

        // Action buttons (stacked on bottom-right like Sodium)
        this.doneW = BUTTON_W;
        this.doneH = BUTTON_H;
        this.applyW = BUTTON_W;
        this.applyH = BUTTON_H;
        this.undoW = BUTTON_W;
        this.undoH = BUTTON_H;
        this.doneX = width - MARGIN - BUTTON_W;
        this.doneY = height - MARGIN - BUTTON_H;
        this.applyX = this.doneX;
        this.applyY = this.doneY - GAP - BUTTON_H;
        this.undoX = this.doneX;
        this.undoY = this.applyY - GAP - BUTTON_H;

        // Center option column
        this.contentX = this.navX + this.navW + GAP;
        this.contentY = this.navY;
        int availW = Math.max(150, this.applyX - GAP - SCROLLBAR_W - 2 - this.contentX);
        this.contentW = Math.min(availW, 340);
        this.contentH = Math.max(80, height - this.contentY - MARGIN);

        this.modHeaderY = this.contentY;
        this.pageHeaderY = this.modHeaderY + ROW_H + PAGE_HEADER_GAP;
        this.headerBottom = this.pageHeaderY + ROW_H;

        this.listLeft = this.contentX;
        this.listRight = this.contentX + this.contentW;
        this.listBottom = height - MARGIN;

        this.shaderButtonW = Math.min(180, this.contentW - 24);
        this.shaderButtonH = BUTTON_H;
        this.shaderButtonX = this.contentX + (this.contentW - this.shaderButtonW) / 2;
        this.shaderButtonY = this.headerBottom + 44;
    }

    private static int countNavGroupBreaks() {
        int breaks = 0;
        int prev = -1;
        for (Category cat : Category.values()) {
            if (prev != -1 && cat.group() != prev) {
                breaks++;
            }
            prev = cat.group();
        }
        return breaks;
    }

    int navItemY(Category target) {
        int y = this.navY + this.navItemH + 2;
        int prevGroup = -1;
        for (Category cat : Category.values()) {
            int g = cat.group();
            if (prevGroup != -1 && g != prevGroup) {
                y += NAV_GROUP_GAP;
            }
            if (cat == target) {
                return y;
            }
            y += this.navItemH;
            prevGroup = g;
        }
        return y;
    }

    void drawScrollBar(GuiGraphicsExtractor graphics, int barTop, int scroll, int maxScroll) {
        if (maxScroll <= 0) {
            return;
        }
        int barX = this.listRight + 2;
        int barHeight = Math.max(10, this.listBottom - barTop);
        graphics.fill(barX, barTop, barX + SCROLLBAR_W, barTop + barHeight,
            VideoSettingsPalette.BG_MEDIUM);
        int thumbH = Math.max(16, barHeight * barHeight / (barHeight + maxScroll));
        int thumbY = barTop + (barHeight - thumbH) * scroll / maxScroll;
        graphics.fill(barX + 1, thumbY, barX + SCROLLBAR_W - 1, thumbY + thumbH,
            VideoSettingsPalette.THEME);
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
