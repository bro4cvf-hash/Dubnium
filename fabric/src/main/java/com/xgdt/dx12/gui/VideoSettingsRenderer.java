package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.cursor.CursorTypes;
import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
import com.xgdt.dx12.gui.VideoSettingsTypes.ListItem;
import com.xgdt.dx12.gui.VideoSettingsTypes.Row;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * Renders the redesigned unified glass Video Settings window: grouped icon sidebar,
 * integrated header search bar, inline section dividers, aligned rows, and footer.
 */
final class VideoSettingsRenderer {
    private static final long ANIM_FAST = Dx12GlassUi.ANIM_FAST;
    private static final long ANIM_NORMAL = Dx12GlassUi.ANIM_NORMAL;

    final Dx12GlassUi.Anim tabAnim = new Dx12GlassUi.Anim();
    private final Map<Category, Dx12GlassUi.Anim> navAnims = new HashMap<>();
    private final Dx12GlassUi.Anim applyAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim doneAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim shaderAnim = new Dx12GlassUi.Anim();

    void drawSidebar(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                     VideoSettingsPalette pal, Category activeCategory, String search,
                     int mouseX, int mouseY, boolean chinese) {
        // Brand mark header
        int bx = lay.navX + 12;
        int by = lay.navY + (VideoSettingsLayout.BRAND_HEIGHT - 10) / 2;
        Dx12GlassUi.drawDisc(graphics, bx + 4, by + 5, 4, pal.accent);
        graphics.text(font, "DX12", bx + 13, by + 1, pal.text, false);
        graphics.text(font, chinese ? "视频" : "Video", bx + 13 + font.width("DX12") + 4,
            by + 1, pal.textMuted, false);
        graphics.fill(lay.navX + 10, lay.navY + VideoSettingsLayout.BRAND_HEIGHT - 1,
            lay.navX + lay.navW - 10, lay.navY + VideoSettingsLayout.BRAND_HEIGHT, pal.divider);

        int itemX = lay.navX + 7;
        int itemW = lay.navW - 14;
        int prevGroup = -1;
        for (Category cat : Category.values()) {
            int y = lay.navItemY(cat);
            if (prevGroup != -1 && cat.group() != prevGroup) {
                int divY = y - VideoSettingsLayout.NAV_GROUP_GAP / 2;
                graphics.fill(lay.navX + 12, divY, lay.navX + lay.navW - 12, divY + 1, pal.divider);
            }
            prevGroup = cat.group();

            boolean selected = search.isEmpty() && cat == activeCategory;
            boolean hovered = VideoSettingsLayout.isInside(mouseX, mouseY, itemX, y,
                itemW, VideoSettingsLayout.NAV_ITEM_HEIGHT);
            if (hovered) {
                graphics.requestCursor(CursorTypes.POINTING_HAND);
            }
            Dx12GlassUi.Anim anim = this.navAnims.computeIfAbsent(cat, k -> new Dx12GlassUi.Anim());
            float hover = anim.target(hovered && !selected ? 1f : 0f, ANIM_FAST);

            if (selected) {
                Dx12GlassUi.roundedRect(graphics, itemX, y, itemW,
                    VideoSettingsLayout.NAV_ITEM_HEIGHT, VideoSettingsLayout.NAV_RADIUS,
                    Dx12GlassUi.alphaMul(pal.accent, Dx12GlassUi.isDark() ? 0.16f : 0.14f));
                Dx12GlassUi.roundedRect(graphics, itemX + 1, y + 4, 2,
                    VideoSettingsLayout.NAV_ITEM_HEIGHT - 8, 1, pal.accent);
            } else if (hover > 0.01f) {
                Dx12GlassUi.roundedRect(graphics, itemX, y, itemW,
                    VideoSettingsLayout.NAV_ITEM_HEIGHT, VideoSettingsLayout.NAV_RADIUS,
                    Dx12GlassUi.onSurface(0.06f * hover));
            }

            int iconColor = selected ? pal.accent : Dx12GlassUi.lerpColor(pal.textMuted, pal.textDim, hover);
            int textColor = selected ? pal.text : Dx12GlassUi.lerpColor(pal.textDim, pal.text, hover);
            int iconSize = 10;
            Dx12GlassUi.drawIcon(graphics, cat.icon(), itemX + 8,
                y + (VideoSettingsLayout.NAV_ITEM_HEIGHT - iconSize) / 2, iconSize, iconColor);
            graphics.text(font, cat.shortLabel(chinese), itemX + 23,
                y + (VideoSettingsLayout.NAV_ITEM_HEIGHT - font.lineHeight) / 2 + 1, textColor, false);
        }
    }

    void drawHeader(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                    VideoSettingsPalette pal, Category category, String search,
                    boolean searchFocused, int itemCount, int mouseX, int mouseY, boolean chinese) {
        int titleX = lay.contentX + VideoSettingsLayout.PANEL_PAD;
        String titleStr = search.isEmpty()
            ? category.label(chinese).getString()
            : (chinese ? "搜索结果" : "Search Results");
        int titleY = lay.contentY + (VideoSettingsLayout.HEADER_HEIGHT - font.lineHeight) / 2 + 1;
        graphics.text(font, titleStr, titleX, titleY, pal.text, false);

        // Count pill (omit on Shaders launcher / DX support header)
        if (itemCount > 0 && (!search.isEmpty()
            || (category != Category.SHADERS && category != Category.DX_SUPPORT))) {
            String countStr = Integer.toString(itemCount);
            int badgeW = Math.max(16, font.width(countStr) + 8);
            int badgeH = 13;
            int badgeX = titleX + font.width(titleStr) + 6;
            int badgeY = lay.contentY + (VideoSettingsLayout.HEADER_HEIGHT - badgeH) / 2;
            if (badgeX + badgeW < lay.searchX - 6) {
                Dx12GlassUi.roundedRect(graphics, badgeX, badgeY, badgeW, badgeH, badgeH / 2,
                    search.isEmpty() ? Dx12GlassUi.onSurface(0.08f)
                        : Dx12GlassUi.alphaMul(pal.accent, 0.22f));
                graphics.text(font, countStr, badgeX + (badgeW - font.width(countStr)) / 2,
                    badgeY + (badgeH - font.lineHeight) / 2 + 1,
                    search.isEmpty() ? pal.textDim : pal.accent, false);
            }
        }

        this.drawSearchBar(graphics, font, lay, pal, search, searchFocused, mouseX, mouseY, chinese);

        int s = VideoSettingsLayout.ICON_BTN_SIZE;
        boolean themeHov = VideoSettingsLayout.isInside(mouseX, mouseY, lay.themeX, lay.iconBtnY, s, s);
        boolean accentHov = VideoSettingsLayout.isInside(mouseX, mouseY, lay.accentX, lay.iconBtnY, s, s);
        boolean closeHov = VideoSettingsLayout.isInside(mouseX, mouseY, lay.closeX, lay.iconBtnY, s, s);
        if (themeHov || accentHov || closeHov) {
            graphics.requestCursor(CursorTypes.POINTING_HAND);
        }
        Dx12GlassUi.drawThemeButton(graphics, lay.themeX, lay.iconBtnY, s, themeHov);
        Dx12GlassUi.drawAccentButton(graphics, lay.accentX, lay.iconBtnY, s, accentHov);
        Dx12GlassUi.drawCloseButton(graphics, lay.closeX, lay.iconBtnY, s, closeHov);
    }

    private void drawSearchBar(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                               VideoSettingsPalette pal, String search, boolean focused,
                               int mouseX, int mouseY, boolean chinese) {
        if (VideoSettingsLayout.isInside(mouseX, mouseY, lay.searchX, lay.searchY, lay.searchW, lay.searchH)) {
            boolean overClear = !search.isEmpty() && VideoSettingsLayout.isInside(mouseX, mouseY,
                lay.searchClearX, lay.searchClearY, lay.searchClearSize, lay.searchClearSize);
            graphics.requestCursor(overClear ? CursorTypes.POINTING_HAND : CursorTypes.IBEAM);
        }
        int r = lay.searchH / 2;
        Dx12GlassUi.roundedRect(graphics, lay.searchX, lay.searchY, lay.searchW, lay.searchH,
            r, focused ? pal.fieldBgFocus : pal.fieldBg);
        Dx12GlassUi.roundedOutline(graphics, lay.searchX, lay.searchY, lay.searchW, lay.searchH,
            r, focused ? Dx12GlassUi.alphaMul(pal.accent, 0.70f) : pal.border);

        int iconSize = 10;
        Dx12GlassUi.drawIcon(graphics, GlassUiAtlas.Icon.SEARCH,
            lay.searchX + 6, lay.searchY + (lay.searchH - iconSize) / 2,
            iconSize, focused ? pal.accent : pal.textMuted);

        int maxTextW = lay.searchW - 22 - (search.isEmpty() ? 4 : 16);
        String display = search.isEmpty() ? (chinese ? "搜索选项..." : "Search...") : search;
        display = font.plainSubstrByWidth(display, Math.max(20, maxTextW));
        int textX = lay.searchX + 19;
        int textY = lay.searchY + (lay.searchH - font.lineHeight) / 2 + 1;
        graphics.text(font, display, textX, textY, search.isEmpty() ? pal.textMuted : pal.text, false);

        if (focused && (System.currentTimeMillis() / 500L) % 2L == 0L) {
            int caretX = textX + (search.isEmpty() ? 0 : font.width(display) + 1);
            graphics.fill(caretX, lay.searchY + 5, caretX + 1, lay.searchY + lay.searchH - 5, pal.accent);
        }
        if (!search.isEmpty()) {
            boolean clearHov = VideoSettingsLayout.isInside(mouseX, mouseY,
                lay.searchClearX, lay.searchClearY, lay.searchClearSize, lay.searchClearSize);
            if (clearHov) {
                Dx12GlassUi.drawDisc(graphics, lay.searchClearX + lay.searchClearSize / 2,
                    lay.searchClearY + lay.searchClearSize / 2, lay.searchClearSize / 2,
                    Dx12GlassUi.onSurface(0.14f));
            }
            Dx12GlassUi.drawIcon(graphics, GlassUiAtlas.Icon.CROSS,
                lay.searchClearX + 3, lay.searchClearY + 3, lay.searchClearSize - 6,
                clearHov ? pal.text : pal.textMuted);
        }
    }

    void drawStatusBanners(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                           VideoSettingsPalette pal, boolean restart,
                           String ngxLine, String xessLine, String reflexLine) {
        int x = lay.listLeft;
        int w = lay.listRight - lay.listLeft;
        int y = lay.headerBottom + 5;
        if (restart) {
            int bh = 15;
            Dx12GlassUi.roundedRect(graphics, x, y, w, bh, 4, 0x26FBBF24);
            Dx12GlassUi.roundedOutline(graphics, x, y, w, bh, 4, 0x4DFBBF24);
            graphics.text(font, Component.translatable("options.restartRequired"),
                x + 7, y + (bh - font.lineHeight) / 2 + 1, 0xFFFDE68A, false);
            y += 18;
        }
        for (String line : new String[]{ngxLine, xessLine, reflexLine}) {
            if (line != null && !line.isEmpty()) {
                graphics.text(font, font.plainSubstrByWidth(line, w), x + 2, y + 1,
                    pal.textMuted, false);
                y += 14;
            }
        }
    }

    void beginTabSlide(GuiGraphicsExtractor graphics) {
        this.tabAnim.target(1f, ANIM_NORMAL);
        float shift = (1f - this.tabAnim.value()) * 10f;
        graphics.pose().pushMatrix();
        graphics.pose().translate(shift, 0f);
    }

    void drawItems(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                   VideoSettingsPalette pal, List<ListItem> items, int rowTop, int scroll,
                   int mouseX, int mouseY, Row draggingRow) {
        if (items.isEmpty()) {
            graphics.centeredText(font, Component.literal("No matching options"),
                lay.contentX + lay.contentW / 2, rowTop + 32, pal.textMuted);
            return;
        }
        graphics.enableScissor(lay.contentX + 1, rowTop, lay.contentX + lay.contentW - 1, lay.listBottom);
        for (ListItem item : items) {
            int y = rowTop + item.y() - scroll;
            if (y + item.height() <= rowTop || y >= lay.listBottom) {
                continue;
            }
            if (item.isSection()) {
                int labelY = y + item.height() - font.lineHeight - 3;
                String sec = item.section();
                graphics.text(font, sec, lay.listLeft + 3, labelY, pal.textMuted, false);
                int lineX = lay.listLeft + 3 + font.width(sec) + 7;
                if (lineX < lay.listRight - 4) {
                    graphics.fill(lineX, labelY + font.lineHeight / 2,
                        lay.listRight - 2, labelY + font.lineHeight / 2 + 1, pal.divider);
                }
                continue;
            }
            Row row = item.row();
            boolean hovered = mouseY >= rowTop && mouseY < lay.listBottom
                && VideoSettingsLayout.isInside(mouseX, mouseY, lay.listLeft, y,
                    lay.listRight - lay.listLeft, item.height());
            this.drawRow(graphics, font, pal, row, lay.listLeft, y, lay.listRight, hovered,
                row == draggingRow);
        }
        graphics.disableScissor();
    }

    private void drawRow(GuiGraphicsExtractor graphics, Font font, VideoSettingsPalette pal,
                         Row row, int x, int y, int rowRight, boolean hovered, boolean dragging) {
        boolean enabled = row.enabled();
        float hover = row.hoverAnim.target((hovered && enabled) || dragging ? 1f : 0f, ANIM_FAST);
        int bg = Dx12GlassUi.lerpColor(pal.rowBg, pal.rowBgHover, hover);
        Dx12GlassUi.roundedRect(graphics, x, y, rowRight - x, VideoSettingsLayout.ROW_HEIGHT,
            VideoSettingsLayout.ROW_RADIUS, bg);
        if (hover > 0.08f) {
            Dx12GlassUi.roundedOutline(graphics, x, y, rowRight - x, VideoSettingsLayout.ROW_HEIGHT,
                VideoSettingsLayout.ROW_RADIUS, Dx12GlassUi.alphaMul(pal.border, hover));
        }

        int labelX = x + VideoSettingsLayout.ROW_PAD_X;
        int textY = y + (VideoSettingsLayout.ROW_HEIGHT - font.lineHeight) / 2 + 1;
        int controlRight = rowRight - VideoSettingsLayout.ROW_PAD_X;

        int maxLabelW = Math.max(60, controlRight - labelX - 165);
        String label = font.plainSubstrByWidth(row.label, maxLabelW);
        graphics.text(font, label, labelX, textY, enabled ? pal.text : pal.textMuted, false);

        if (row.impact != null) {
            int dotX = labelX + font.width(label) + 7;
            if (dotX + 6 < controlRight - 100) {
                int dotColor = row.impact.color(Dx12GlassUi.isDark());
                Dx12GlassUi.drawDisc(graphics, dotX, y + VideoSettingsLayout.ROW_HEIGHT / 2, 2,
                    enabled ? dotColor : Dx12GlassUi.alphaMul(dotColor, 0.35f));
            }
        }
        VideoSettingsControls.drawControl(graphics, font, pal, row, y, textY, controlRight,
            hover, hovered, enabled, dragging);
    }

    void drawShaderPage(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                        VideoSettingsPalette pal, int mouseX, int mouseY, boolean chinese) {
        int centerX = lay.contentX + lay.contentW / 2;
        ShaderPackManager manager = ShaderPackManager.getInstance();
        ShaderPack pack = manager.activePack();
        boolean active = manager.isEnabled() && pack != null;
        String status = !active
            ? (chinese ? "光影：已关闭" : "Shaders: Disabled")
            : (chinese ? "当前光影：" : "Active: ") + pack.displayName()
                + " (" + pack.manifest().passes().size() + (chinese ? " pass)" : " passes)");

        int cardW = Math.min(300, lay.contentW - 36);
        int cardH = 92;
        int cardX = centerX - cardW / 2;
        int cardY = lay.headerBottom + 24;
        Dx12GlassUi.roundedRect(graphics, cardX, cardY, cardW, cardH, 8, pal.rowBg);
        Dx12GlassUi.roundedOutline(graphics, cardX, cardY, cardW, cardH, 8, pal.border);
        graphics.centeredText(font, Component.literal(status), centerX, cardY + 16,
            active ? pal.accent : pal.text);

        lay.shaderButtonY = cardY + 34;
        boolean btnHov = VideoSettingsLayout.isInside(mouseX, mouseY, lay.shaderButtonX,
            lay.shaderButtonY, lay.shaderButtonW, lay.shaderButtonH);
        if (btnHov) {
            graphics.requestCursor(CursorTypes.POINTING_HAND);
        }
        this.drawButton(graphics, font, pal, this.shaderAnim,
            chinese ? "打开光影设置…" : "Open Shader Packs...",
            lay.shaderButtonX, lay.shaderButtonY, lay.shaderButtonW, lay.shaderButtonH,
            btnHov, true);

        String hint = chinese
            ? "光影包（.zip）放在 shaderpacks/ 目录"
            : "Place shader pack .zip files inside shaderpacks/";
        graphics.centeredText(font, Component.literal(hint), centerX, cardY + 68, pal.textMuted);
    }

    void drawFooter(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                    VideoSettingsPalette pal, int mouseX, int mouseY, boolean chinese,
                    boolean savedFlash) {
        int hintY = lay.footerTop + (VideoSettingsLayout.FOOTER_HEIGHT - font.lineHeight) / 2 + 1;
        String hint = savedFlash
            ? (chinese ? "已保存设置" : "Settings saved")
            : (chinese ? "右键反向切换 · Ctrl+F 搜索" : "Right-click cycles back · Ctrl+F search");
        graphics.text(font, hint, lay.listLeft, hintY,
            savedFlash ? 0xFF4ADE80 : pal.textMuted, false);

        boolean applyHov = VideoSettingsLayout.isInside(mouseX, mouseY, lay.applyX, lay.applyY,
            lay.applyW, lay.applyH);
        boolean doneHov = VideoSettingsLayout.isInside(mouseX, mouseY, lay.doneX, lay.doneY,
            lay.doneW, lay.doneH);
        if (applyHov || doneHov) {
            graphics.requestCursor(CursorTypes.POINTING_HAND);
        }
        this.drawButton(graphics, font, pal, this.applyAnim, "Apply",
            lay.applyX, lay.applyY, lay.applyW, lay.applyH, applyHov, false);
        this.drawButton(graphics, font, pal, this.doneAnim, CommonComponents.GUI_DONE.getString(),
            lay.doneX, lay.doneY, lay.doneW, lay.doneH, doneHov, true);
    }

    private void drawButton(GuiGraphicsExtractor graphics, Font font, VideoSettingsPalette pal,
                            Dx12GlassUi.Anim anim, String label, int x, int y, int w, int h,
                            boolean hovered, boolean primary) {
        float hover = anim.target(hovered ? 1f : 0f, ANIM_FAST);
        int r = h / 2;
        if (primary) {
            int bg = Dx12GlassUi.lerpColor(Dx12GlassUi.alphaMul(pal.accent, 0.88f), pal.accent, hover);
            Dx12GlassUi.roundedRect(graphics, x, y, w, h, r, bg);
            graphics.text(font, label, x + (w - font.width(label)) / 2,
                y + (h - font.lineHeight) / 2 + 1, pal.onAccent, false);
            return;
        }
        int bg = Dx12GlassUi.onSurface(0.06f + 0.08f * hover);
        Dx12GlassUi.roundedRect(graphics, x, y, w, h, r, bg);
        Dx12GlassUi.roundedOutline(graphics, x, y, w, h, r,
            Dx12GlassUi.lerpColor(pal.border, Dx12GlassUi.alphaMul(pal.accent, 0.55f), hover));
        graphics.text(font, label, x + (w - font.width(label)) / 2,
            y + (h - font.lineHeight) / 2 + 1,
            Dx12GlassUi.lerpColor(pal.textDim, pal.text, hover), false);
    }
}
