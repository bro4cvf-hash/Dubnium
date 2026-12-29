package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.cursor.CursorTypes;
import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
import com.xgdt.dx12.gui.VideoSettingsTypes.ListItem;
import com.xgdt.dx12.gui.VideoSettingsTypes.Row;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.List;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * Renders the Sodium 0.9.4-style flat Video Settings screen: translucent dark strips,
 * mint/teal accents, right-edge selection bar, shadowed MC font, and muted Apply/Done states.
 */
final class VideoSettingsRenderer {
    void drawTopBar(GuiGraphicsExtractor g, Font font, VideoSettingsLayout lay,
                    String search, boolean searchFocused, boolean dirty,
                    int mouseX, int mouseY, boolean chinese) {
        // Search box
        boolean searchHov = VideoSettingsLayout.isInside(
            mouseX, mouseY, lay.searchX, lay.searchY, lay.searchW, lay.searchH);
        boolean overClear = !search.isEmpty() && VideoSettingsLayout.isInside(
            mouseX, mouseY, lay.searchClearX, lay.searchClearY,
            lay.searchClearSize, lay.searchClearSize);
        if (searchHov) {
            g.requestCursor(overClear ? CursorTypes.POINTING_HAND : CursorTypes.IBEAM);
        }
        g.fill(lay.searchX, lay.searchY, lay.searchX + lay.searchW,
            lay.searchY + lay.searchH,
            searchFocused ? VideoSettingsPalette.BG_HOVER : VideoSettingsPalette.BG_DEFAULT);
        if (searchFocused) {
            VideoSettingsPalette.drawBorder(g, lay.searchX, lay.searchY,
                lay.searchW, lay.searchH, VideoSettingsPalette.THEME);
        }

        int maxTextW = lay.searchW - 14 - (search.isEmpty() ? 0 : 16);
        String display = search.isEmpty() ? (chinese ? "搜索..." : "Search...") : search;
        display = font.plainSubstrByWidth(display, Math.max(20, maxTextW));
        int textX = lay.searchX + VideoSettingsLayout.ROW_PAD_X;
        int textY = lay.searchY + (lay.searchH - font.lineHeight) / 2 + 1;
        g.text(font, display, textX, textY,
            search.isEmpty() ? VideoSettingsPalette.FG_DISABLED : VideoSettingsPalette.FG, true);

        if (searchFocused && (System.currentTimeMillis() / 500L) % 2L == 0L) {
            int caretX = textX + (search.isEmpty() ? 0 : font.width(display) + 1);
            g.fill(caretX, lay.searchY + 5, caretX + 1,
                lay.searchY + lay.searchH - 5, VideoSettingsPalette.FG);
        }
        if (!search.isEmpty()) {
            int cx = lay.searchClearX + (lay.searchClearSize - font.width("x")) / 2;
            int cy = lay.searchClearY + (lay.searchClearSize - font.lineHeight) / 2 + 1;
            g.text(font, "x", cx, cy,
                overClear ? VideoSettingsPalette.FG : VideoSettingsPalette.FG_DISABLED, true);
        }

        // Top-right close [x] button (muted when pending changes exist, matching Sodium)
        boolean closeEnabled = !dirty;
        boolean closeHov = closeEnabled && VideoSettingsLayout.isInside(
            mouseX, mouseY, lay.closeX, lay.closeY,
            VideoSettingsLayout.CLOSE_SIZE, VideoSettingsLayout.CLOSE_SIZE);
        if (closeHov) {
            g.requestCursor(CursorTypes.POINTING_HAND);
        }
        VideoSettingsPalette.drawFlatButton(g, font, "x",
            lay.closeX, lay.closeY,
            VideoSettingsLayout.CLOSE_SIZE, VideoSettingsLayout.CLOSE_SIZE,
            closeHov, closeEnabled, false);
    }

    void drawSidebar(GuiGraphicsExtractor g, Font font, VideoSettingsLayout lay,
                     Category activeCategory, String search,
                     int mouseX, int mouseY, boolean chinese) {
        // Mod header entry at top of sidebar
        int headH = lay.navItemH;
        g.fill(lay.navX, lay.navY, lay.navX + lay.navW, lay.navY + headH,
            VideoSettingsPalette.BG_DARKER);
        int textY = lay.navY + (headH - font.lineHeight) / 2 + 1;
        g.text(font, "DX12", lay.navX + VideoSettingsLayout.ROW_PAD_X, textY,
            VideoSettingsPalette.THEME, true);
        String ver = "0.1.0";
        int verX = lay.navX + lay.navW - VideoSettingsLayout.ROW_PAD_X - font.width(ver);
        if (verX > lay.navX + 36) {
            g.text(font, ver, verX, textY, VideoSettingsPalette.FG_DISABLED, true);
        }

        for (Category cat : Category.values()) {
            int y = lay.navItemY(cat);
            int h = lay.navItemH;
            boolean selected = search.isEmpty() && cat == activeCategory;
            boolean hovered = VideoSettingsLayout.isInside(mouseX, mouseY, lay.navX, y, lay.navW, h);
            if (hovered) {
                g.requestCursor(CursorTypes.POINTING_HAND);
            }

            int bg = hovered
                ? VideoSettingsPalette.BG_HOVER
                : VideoSettingsPalette.BG_DEFAULT;
            g.fill(lay.navX, y, lay.navX + lay.navW, y + h, bg);

            if (selected) {
                g.fill(lay.navX + lay.navW - VideoSettingsLayout.NAV_BAR_W, y,
                    lay.navX + lay.navW, y + h, VideoSettingsPalette.THEME);
            }

            int labelColor = selected || hovered
                ? VideoSettingsPalette.FG
                : VideoSettingsPalette.THEME_DIM;
            int ly = y + (h - font.lineHeight) / 2 + 1;
            String label = font.plainSubstrByWidth(
                cat.shortLabel(chinese), lay.navW - VideoSettingsLayout.ROW_PAD_X * 2 - 4);
            g.text(font, label, lay.navX + VideoSettingsLayout.ROW_PAD_X, ly, labelColor, true);
        }
    }

    void drawContentHeaders(GuiGraphicsExtractor g, Font font, VideoSettingsLayout lay,
                            Category category, String search, int itemCount, boolean chinese) {
        // Mod header bar (BG_DARKER)
        g.fill(lay.contentX, lay.modHeaderY, lay.listRight,
            lay.modHeaderY + VideoSettingsLayout.ROW_H, VideoSettingsPalette.BG_DARKER);
        int modTextY = lay.modHeaderY + (VideoSettingsLayout.ROW_H - font.lineHeight) / 2 + 1;
        g.text(font, "DX12", lay.contentX + VideoSettingsLayout.ROW_PAD_X, modTextY,
            VideoSettingsPalette.FG, true);

        // Page header bar (BG_DEFAULT, diamond prefix in THEME)
        g.fill(lay.contentX, lay.pageHeaderY, lay.listRight,
            lay.pageHeaderY + VideoSettingsLayout.ROW_H, VideoSettingsPalette.BG_DEFAULT);
        int pageTextY = lay.pageHeaderY + (VideoSettingsLayout.ROW_H - font.lineHeight) / 2 + 1;
        String title = search.isEmpty()
            ? category.label(chinese).getString()
            : (chinese ? "搜索结果 (" + itemCount + ")" : "Search Results (" + itemCount + ")");
        g.text(font, "◆ " + title, lay.contentX + VideoSettingsLayout.ROW_PAD_X, pageTextY,
            VideoSettingsPalette.THEME, true);
    }

    void drawStatusBanners(GuiGraphicsExtractor g, Font font, VideoSettingsLayout lay,
                           boolean restart, String ngxLine, String xessLine, String reflexLine) {
        int x = lay.listLeft;
        int w = lay.listRight - lay.listLeft;
        int y = lay.headerBottom + VideoSettingsLayout.GROUP_GAP;
        if (restart) {
            int bh = 16;
            g.fill(x, y, x + w, y + bh, VideoSettingsPalette.WARN_BG);
            VideoSettingsPalette.drawBorder(g, x, y, w, bh, VideoSettingsPalette.WARN_BORDER);
            g.text(font, Component.translatable("options.restartRequired"),
                x + VideoSettingsLayout.ROW_PAD_X,
                y + (bh - font.lineHeight) / 2 + 1, VideoSettingsPalette.WARN_TEXT, true);
            y += bh + VideoSettingsLayout.GROUP_GAP;
        }
        for (String line : new String[]{ngxLine, xessLine, reflexLine}) {
            if (line != null && !line.isEmpty()) {
                int lh = 13;
                g.fill(x, y, x + w, y + lh, VideoSettingsPalette.BG_MEDIUM);
                g.text(font, font.plainSubstrByWidth(line, w - VideoSettingsLayout.ROW_PAD_X * 2),
                    x + VideoSettingsLayout.ROW_PAD_X,
                    y + (lh - font.lineHeight) / 2 + 1,
                    VideoSettingsPalette.FG_DISABLED, true);
                y += lh + 1;
            }
        }
    }

    void drawItems(GuiGraphicsExtractor g, Font font, VideoSettingsLayout lay,
                   List<ListItem> items, int rowTop, int scroll,
                   int mouseX, int mouseY, Row draggingRow) {
        if (items.isEmpty()) {
            g.fill(lay.listLeft, rowTop, lay.listRight, rowTop + 26,
                VideoSettingsPalette.BG_DEFAULT);
            g.centeredText(font, Component.literal("No matching options"),
                lay.listLeft + (lay.listRight - lay.listLeft) / 2,
                rowTop + 9, VideoSettingsPalette.FG_DISABLED);
            return;
        }
        g.enableScissor(lay.listLeft, rowTop, lay.listRight, lay.listBottom);
        for (ListItem item : items) {
            int y = rowTop + item.y() - scroll;
            if (y + item.height() <= rowTop || y >= lay.listBottom) {
                continue;
            }
            if (item.isSection()) {
                g.fill(lay.listLeft, y, lay.listRight, y + item.height(),
                    VideoSettingsPalette.BG_MEDIUM);
                int ly = y + (item.height() - font.lineHeight) / 2 + 1;
                g.text(font, item.section(),
                    lay.listLeft + VideoSettingsLayout.ROW_PAD_X, ly,
                    VideoSettingsPalette.FG_DISABLED, true);
                continue;
            }
            Row row = item.row();
            boolean hovered = mouseY >= rowTop && mouseY < lay.listBottom
                && VideoSettingsLayout.isInside(mouseX, mouseY, lay.listLeft, y,
                    lay.listRight - lay.listLeft, item.height());
            this.drawRow(g, font, row, lay.listLeft, y, lay.listRight, hovered,
                row == draggingRow);
        }
        g.disableScissor();
    }

    private void drawRow(GuiGraphicsExtractor g, Font font, Row row,
                         int x, int y, int rowRight, boolean hovered, boolean dragging) {
        boolean enabled = row.enabled();
        boolean active = (hovered && enabled) || dragging;
        int w = rowRight - x;
        int h = VideoSettingsLayout.ROW_H;

        g.fill(x, y, x + w, y + h,
            active ? VideoSettingsPalette.BG_HOVER : VideoSettingsPalette.BG_DEFAULT);
        if (active) {
            VideoSettingsPalette.drawBorder(g, x, y, w, h, VideoSettingsPalette.FG);
        }

        int labelX = x + VideoSettingsLayout.ROW_PAD_X;
        int textY = y + (h - font.lineHeight) / 2 + 1;
        int controlRight = rowRight - VideoSettingsLayout.ROW_PAD_X;

        String rawLabel = row.isChanged() && enabled ? row.label + " *" : row.label;
        int reserve = (row.kind == VideoSettingsTypes.Kind.SLIDER && active) ? 148 : 96;
        int maxLabelW = Math.max(48, controlRight - labelX - reserve);
        String label = font.plainSubstrByWidth(rawLabel, maxLabelW);
        int labelColor = !enabled
            ? VideoSettingsPalette.FG_DISABLED
            : (row.isChanged() ? VideoSettingsPalette.THEME_LIGHTER : VideoSettingsPalette.FG);
        g.text(font, label, labelX, textY, labelColor, true);

        VideoSettingsControls.drawControl(g, font, row, y, textY, controlRight,
            hovered, enabled, dragging);
    }

    void drawShaderPage(GuiGraphicsExtractor g, Font font, VideoSettingsLayout lay,
                        int mouseX, int mouseY, boolean chinese) {
        int x = lay.listLeft;
        int y = lay.headerBottom + VideoSettingsLayout.GROUP_GAP;
        int w = lay.listRight - lay.listLeft;
        int h = 84;
        g.fill(x, y, x + w, y + h, VideoSettingsPalette.BG_DEFAULT);

        int centerX = x + w / 2;
        ShaderPackManager manager = ShaderPackManager.getInstance();
        ShaderPack pack = manager.activePack();
        boolean active = manager.isEnabled() && pack != null;
        String status = !active
            ? (chinese ? "光影：已关闭" : "Shaders: Disabled")
            : (chinese ? "当前光影：" : "Active: ") + pack.displayName()
                + " (" + pack.manifest().passes().size() + (chinese ? " pass)" : " passes)");
        g.centeredText(font, Component.literal(status), centerX, y + 12,
            active ? VideoSettingsPalette.THEME : VideoSettingsPalette.FG);

        lay.shaderButtonY = y + 32;
        boolean btnHov = VideoSettingsLayout.isInside(mouseX, mouseY, lay.shaderButtonX,
            lay.shaderButtonY, lay.shaderButtonW, lay.shaderButtonH);
        if (btnHov) {
            g.requestCursor(CursorTypes.POINTING_HAND);
        }
        VideoSettingsPalette.drawFlatButton(g, font,
            chinese ? "打开光影设置..." : "Open Shader Packs...",
            lay.shaderButtonX, lay.shaderButtonY, lay.shaderButtonW, lay.shaderButtonH,
            btnHov, true, true);

        String hint = chinese
            ? "光影包 (.zip) 放在 shaderpacks/ 目录"
            : "Place shader pack .zip files inside shaderpacks/";
        g.centeredText(font, Component.literal(hint), centerX, y + 62,
            VideoSettingsPalette.FG_DISABLED);
    }

    void drawActionButtons(GuiGraphicsExtractor g, Font font, VideoSettingsLayout lay,
                           boolean dirty, boolean savedFlash,
                           int mouseX, int mouseY, boolean chinese) {
        if (savedFlash && !dirty) {
            String saved = chinese ? "已保存" : "Saved";
            int sy = lay.applyY - font.lineHeight - 5;
            g.centeredText(font, Component.literal(saved),
                lay.applyX + lay.applyW / 2, sy, VideoSettingsPalette.FG_SAVED);
        }

        // Undo (shown only when there are pending changes, matching Sodium)
        if (dirty) {
            boolean undoHov = VideoSettingsLayout.isInside(
                mouseX, mouseY, lay.undoX, lay.undoY, lay.undoW, lay.undoH);
            if (undoHov) {
                g.requestCursor(CursorTypes.POINTING_HAND);
            }
            VideoSettingsPalette.drawFlatButton(g, font,
                chinese ? "撤销" : "Undo",
                lay.undoX, lay.undoY, lay.undoW, lay.undoH,
                undoHov, true, false);
        }

        // Apply (active when dirty, MUTED when not usable)
        boolean applyHov = dirty && VideoSettingsLayout.isInside(
            mouseX, mouseY, lay.applyX, lay.applyY, lay.applyW, lay.applyH);
        if (applyHov) {
            g.requestCursor(CursorTypes.POINTING_HAND);
        }
        VideoSettingsPalette.drawFlatButton(g, font,
            chinese ? "应用" : "Apply",
            lay.applyX, lay.applyY, lay.applyW, lay.applyH,
            applyHov, dirty, dirty);

        // Done (active when clean, muted when dirty, matching Sodium)
        boolean doneEnabled = !dirty;
        boolean doneHov = doneEnabled && VideoSettingsLayout.isInside(
            mouseX, mouseY, lay.doneX, lay.doneY, lay.doneW, lay.doneH);
        if (doneHov) {
            g.requestCursor(CursorTypes.POINTING_HAND);
        }
        VideoSettingsPalette.drawFlatButton(g, font,
            CommonComponents.GUI_DONE.getString(),
            lay.doneX, lay.doneY, lay.doneW, lay.doneH,
            doneHov, doneEnabled, false);
    }
}
