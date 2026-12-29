package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.InputConstants;
import com.xgdt.dx12.gui.VideoSettingsCapabilities.Capabilities;
import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
import com.xgdt.dx12.gui.VideoSettingsTypes.ListItem;
import com.xgdt.dx12.gui.VideoSettingsTypes.Row;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * gl4dx12 Video Settings screen modeled directly after Sodium 0.9.4: flat translucent panels,
 * mint/teal accents, right-edge selection bar, staged pending changes, and muted Apply/Done states.
 */
public class Dx12VideoSettingsScreen extends VideoSettingsScreen {
    private final List<Row> allRows = new ArrayList<>();
    private final Map<OptionInstance<?>, Row> rowsByOpt = new HashMap<>();
    private final VideoSettingsLayout layout = new VideoSettingsLayout();
    private final VideoSettingsOptions modOpts = new VideoSettingsOptions();
    private final VideoSettingsRenderer renderer = new VideoSettingsRenderer();
    private final VideoSettingsController ctrl = new VideoSettingsController();

    private Category category = Category.DISPLAY;
    private int scroll;
    private int maxScroll;
    private String search = "";
    private boolean searchFocused;
    private Row draggingRow;
    private long savedUntilMs;
    private Capabilities capabilityCache;

    public Dx12VideoSettingsScreen(Screen lastScreen, Minecraft minecraft, Options options) {
        super(lastScreen, minecraft, options);
    }

    @Override
    protected void init() {
        this.clearWidgets();
        this.scroll = 0;
        this.searchFocused = false;
        this.draggingRow = null;
        this.ctrl.resetStatuses();
        this.modOpts.buildFullscreenResolutionOption(this.minecraft);
        this.modOpts.buildUpscalingOptions(this::isChinese, this.ctrl::invalidateReflexStatus);
        VideoSettingsRowBuilder.buildRows(this.allRows, this.options, this.modOpts);
        this.rowsByOpt.clear();
        for (Row row : this.allRows) {
            this.rowsByOpt.put(row.option, row);
            row.setValueLookup(opt -> {
                Row target = this.rowsByOpt.get(opt);
                return target != null ? target.currentValue() : opt.get();
            });
        }
    }

    @Override
    public void tick() {
    }

    @Override
    protected void repositionElements() {
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return !this.hasPendingChanges();
    }

    private boolean hasPendingChanges() {
        return VideoSettingsController.hasPendingChanges(this.allRows);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        super.extractBackground(graphics, mouseX, mouseY, a);
        if (this.minecraft.options.getMenuBackgroundBlurriness() < 1) {
            graphics.nextStratum();
            graphics.blurBeforeThisStratum();
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        this.layout.compute(this.width, this.height, this.font);
        List<Row> shown = this.shownRows();
        List<ListItem> items = VideoSettingsController.buildListItems(shown, this.search.isEmpty());
        this.updateMaxScroll(items);

        boolean chinese = this.isChinese();
        boolean dirty = this.hasPendingChanges();
        this.renderer.drawTopBar(graphics, this.font, this.layout,
            this.search, this.searchFocused, dirty, mouseX, mouseY, chinese);
        this.renderer.drawSidebar(graphics, this.font, this.layout,
            this.category, this.search, mouseX, mouseY, chinese);
        this.renderer.drawContentHeaders(graphics, this.font, this.layout,
            this.category, this.search, shown.size(), chinese);
        this.drawContent(graphics, items, mouseX, mouseY, chinese);
        this.renderer.drawActionButtons(graphics, this.font, this.layout, dirty,
            System.currentTimeMillis() < this.savedUntilMs, mouseX, mouseY, chinese);

        if (this.draggingRow == null && !this.isSupportPage() && !this.isShaderPage()) {
            int rowTop = this.ctrl.rowsTop(this.layout, this.options, this.search, this.category);
            Row hoveredRow = VideoSettingsController.rowAt(items, this.layout, rowTop,
                this.scroll, mouseX, mouseY);
            if (hoveredRow != null && hoveredRow.tooltipKey != null) {
                VideoSettingsPalette.drawTooltip(graphics, this.font,
                    Component.translatable(hoveredRow.tooltipKey),
                    hoveredRow.impact, chinese, mouseX, mouseY, this.width, this.height);
            }
        }
    }

    private void updateMaxScroll(List<ListItem> items) {
        if (this.isSupportPage()) {
            int listTop = VideoSettingsCapabilities.supportListTop(
                this.font, this.capabilities(), this.layout, this.isChinese());
            int visible = Math.max(0, this.layout.listBottom - listTop);
            int count = VideoSettingsCapabilities.supportEntries(this.capabilities(), this.isChinese()).size();
            this.maxScroll = Math.max(0, count * VideoSettingsLayout.ROW_H - visible);
        } else if (this.isShaderPage()) {
            this.maxScroll = 0;
        } else {
            int rowTop = this.ctrl.rowsTop(this.layout, this.options, this.search, this.category);
            int visible = Math.max(0, this.layout.listBottom - rowTop);
            this.maxScroll = Math.max(0, VideoSettingsController.totalListHeight(items) - visible);
        }
        this.scroll = Mth.clamp(this.scroll, 0, this.maxScroll);
    }

    private void drawContent(GuiGraphicsExtractor graphics, List<ListItem> items,
                             int mouseX, int mouseY, boolean chinese) {
        if (this.isSupportPage()) {
            VideoSettingsCapabilities.drawSupportPage(graphics, this.font, this.layout,
                this.capabilities(), this.scroll, this.maxScroll, chinese);
            return;
        }
        if (this.isShaderPage()) {
            this.renderer.drawShaderPage(graphics, this.font, this.layout,
                mouseX, mouseY, chinese);
            return;
        }

        String ngx = this.ctrl.showsNgxStatusLine(this.search, this.category)
            ? this.ctrl.ngxStatusLine() : null;
        String xess = this.ctrl.showsXessStatusLine(this.search, this.category)
            ? this.ctrl.xessStatusLine() : null;
        String reflex = this.ctrl.showsReflexStatusLine(this.search, this.category)
            ? this.ctrl.reflexStatusLine() : null;
        this.renderer.drawStatusBanners(graphics, this.font, this.layout,
            this.options.isRestartRequiredToApplyVideoSettings(), ngx, xess, reflex);

        int rowTop = this.ctrl.rowsTop(this.layout, this.options, this.search, this.category);
        this.renderer.drawItems(graphics, this.font, this.layout,
            items, rowTop, this.scroll, mouseX, mouseY, this.draggingRow);
        this.layout.drawScrollBar(graphics, rowTop, this.scroll, this.maxScroll);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mx = event.x();
        double my = event.y();
        int button = event.button();
        if (button != InputConstants.MOUSE_BUTTON_LEFT && button != InputConstants.MOUSE_BUTTON_RIGHT) {
            return super.mouseClicked(event, doubleClick);
        }
        VideoSettingsLayout lay = this.layout;
        boolean dirty = this.hasPendingChanges();

        if (button == InputConstants.MOUSE_BUTTON_LEFT) {
            if (!this.search.isEmpty() && VideoSettingsLayout.isInside(mx, my,
                lay.searchClearX, lay.searchClearY, lay.searchClearSize, lay.searchClearSize)) {
                this.search = "";
                this.scroll = 0;
                VideoSettingsController.playClick(this.minecraft);
                return true;
            }
            if (VideoSettingsLayout.isInside(mx, my, lay.searchX, lay.searchY, lay.searchW, lay.searchH)) {
                this.searchFocused = true;
                return true;
            }
            this.searchFocused = false;

            if (VideoSettingsLayout.isInside(mx, my, lay.closeX, lay.closeY,
                VideoSettingsLayout.CLOSE_SIZE, VideoSettingsLayout.CLOSE_SIZE)
                || VideoSettingsLayout.isInside(mx, my, lay.doneX, lay.doneY, lay.doneW, lay.doneH)) {
                if (!dirty) {
                    this.onClose();
                }
                return true;
            }
            if (VideoSettingsLayout.isInside(mx, my, lay.applyX, lay.applyY, lay.applyW, lay.applyH)) {
                if (dirty) {
                    VideoSettingsController.applyAll(this.allRows, this.options);
                    this.savedUntilMs = System.currentTimeMillis() + 1800L;
                    VideoSettingsController.playClick(this.minecraft);
                }
                return true;
            }
            if (dirty && VideoSettingsLayout.isInside(mx, my, lay.undoX, lay.undoY, lay.undoW, lay.undoH)) {
                VideoSettingsController.undoAll(this.allRows);
                VideoSettingsController.playClick(this.minecraft);
                return true;
            }

            Category hit = VideoSettingsController.navCategoryAt(lay, mx, my);
            if (hit != null) {
                this.search = "";
                this.category = hit;
                this.scroll = 0;
                VideoSettingsController.playClick(this.minecraft);
                if (hit == Category.SHADERS) {
                    this.minecraft.setScreenAndShow(new Dx12ShaderPackScreen(this));
                }
                return true;
            }

            if (this.isShaderPage() && VideoSettingsLayout.isInside(mx, my,
                lay.shaderButtonX, lay.shaderButtonY, lay.shaderButtonW, lay.shaderButtonH)) {
                this.minecraft.setScreenAndShow(new Dx12ShaderPackScreen(this));
                return true;
            }
        }

        if (!this.isSupportPage() && !this.isShaderPage()) {
            List<ListItem> items = VideoSettingsController.buildListItems(
                this.shownRows(), this.search.isEmpty());
            int rowTop = this.ctrl.rowsTop(lay, this.options, this.search, this.category);
            Row row = VideoSettingsController.rowAt(items, lay, rowTop, this.scroll, mx, my);
            return VideoSettingsController.handleRowClick(row, mx, button, lay,
                this.minecraft, this.modOpts, this.rowsByOpt, r -> this.draggingRow = r);
        }
        return true;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (this.draggingRow != null && VideoSettingsController.isPrimaryClick(event)) {
            this.draggingRow.setValueFromMouse(this.layout, event.x());
            VideoSettingsController.enforceExclusions(this.draggingRow, this.modOpts, this.rowsByOpt);
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (this.draggingRow != null) {
            this.draggingRow = null;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
        VideoSettingsLayout lay = this.layout;
        if (VideoSettingsLayout.isInside(x, y, lay.contentX, lay.contentY, lay.contentW + 10, lay.contentH)) {
            this.scroll = VideoSettingsController.clampScroll(this.scroll, this.maxScroll, scrollY);
            return true;
        }
        return super.mouseScrolled(x, y, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.hasControlDown() && event.key() == InputConstants.KEY_F) {
            this.searchFocused = true;
            return true;
        }
        if (this.searchFocused) {
            if (event.isEscape()) {
                this.search = "";
                this.searchFocused = false;
                this.scroll = 0;
                return true;
            }
            if (event.key() == InputConstants.KEY_BACKSPACE && !this.search.isEmpty()) {
                this.search = this.search.substring(0, this.search.length() - 1);
                this.scroll = 0;
                return true;
            }
            if (event.key() == InputConstants.KEY_RETURN || event.key() == InputConstants.KEY_NUMPADENTER) {
                this.searchFocused = false;
                return true;
            }
        } else if (event.key() == InputConstants.KEY_SLASH) {
            this.searchFocused = true;
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        if (this.searchFocused && event.isAllowedChatCharacter()) {
            this.search += event.codepointAsString();
            this.scroll = 0;
            return true;
        }
        return super.charTyped(event);
    }

    private boolean isSupportPage() {
        return this.search.isEmpty() && this.category == Category.DX_SUPPORT;
    }

    private boolean isShaderPage() {
        return this.search.isEmpty() && this.category == Category.SHADERS;
    }

    private boolean isChinese() {
        String code = this.minecraft.getLanguageManager().getSelected();
        return code != null && code.toLowerCase(Locale.ROOT).startsWith("zh");
    }

    private Capabilities capabilities() {
        if (this.capabilityCache == null) {
            this.capabilityCache = Capabilities.load();
        }
        return this.capabilityCache;
    }

    private List<Row> shownRows() {
        return VideoSettingsController.shownRows(this.allRows, this.search, this.category);
    }
}
