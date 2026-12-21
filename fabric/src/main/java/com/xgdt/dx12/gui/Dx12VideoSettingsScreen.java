package com.xgdt.dx12.gui;

import com.xgdt.dx12.gui.VideoSettingsCapabilities.Capabilities;
import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
import com.xgdt.dx12.gui.VideoSettingsTypes.Row;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
 * gl4dx12 自定义视频设置界面。
 *
 * <p>外观照搬 Reese's Sodium Options：整屏深色面板、顶部搜索栏、左侧分组导航、
 * 右侧"左标签 + 右对齐控件"的选项行，底部 Apply / Done。
 *
 * <p>选项本身仍然直接读写原版 {@link Options} 里的 {@link OptionInstance}，
 * 因此行为、存档、快捷键与重启提示全部保持不变；仅额外把"图形 API"行灰化并
 * 固定显示当前实际后端。
 */
public class Dx12VideoSettingsScreen extends VideoSettingsScreen {
    private final List<Row> allRows = new ArrayList<>();
    private final VideoSettingsPalette palette = new VideoSettingsPalette();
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

    /** DX 支持页的显卡能力数据；首次进入该页时通过 JNI 读取并缓存。 */
    private Capabilities capabilityCache;

    public Dx12VideoSettingsScreen(Screen lastScreen, Minecraft minecraft, Options options) {
        super(lastScreen, minecraft, options);
    }

    // ------------------------------------------------------------------
    // 初始化
    // ------------------------------------------------------------------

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
    }

    /**
     * 不使用原版 OptionsList，因此跳过它的 tick 逻辑（否则会向界面塞入一个
     * 没有布局的 StringWidget）。重启用警示改为每帧直接绘制。
     */
    @Override
    public void tick() {
    }

    @Override
    protected void repositionElements() {
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        // 世界/全景背景交给父类；玻璃面板绘制在它之上的 stratum 里。
        super.extractBackground(graphics, mouseX, mouseY, a);
        // 父类在 menuBackgroundBlurriness >= 1 时已经模糊过一次（一帧只能模糊一次），
        // 因此只有在它没有模糊时才补一次，保证背景一定是高斯模糊的。
        if (this.minecraft.options.getMenuBackgroundBlurriness() < 1) {
            graphics.nextStratum();
            graphics.blurBeforeThisStratum();
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        this.palette.refresh();
        this.layout.compute(this.width, this.height, this.font);
        this.updateMaxScroll();

        VideoSettingsLayout.drawGlassPanel(graphics, this.layout.navX, this.layout.navY,
            this.layout.navW, this.layout.navH, this.palette.navTop, this.palette.navBottom,
            this.palette.shadow);
        VideoSettingsLayout.drawGlassPanel(graphics, this.layout.contentX, this.layout.contentY,
            this.layout.contentW, this.layout.contentH, this.palette.panelTop,
            this.palette.panelBottom, this.palette.shadow);

        boolean chinese = this.isChinese();
        this.renderer.drawTopBar(graphics, this.font, this.layout, this.palette,
            this.search, this.searchFocused, mouseX, mouseY);
        this.renderer.drawNav(graphics, this.font, this.layout, this.palette,
            this.category, this.search, mouseX, mouseY, chinese);
        this.drawContent(graphics, mouseX, mouseY, chinese);
        this.renderer.drawFooter(graphics, this.font, this.layout, this.palette, mouseX, mouseY);

        // 悬浮提示与性能影响徽章：渲染在所有面板之上，拖拽滑块时隐藏。
        if (this.draggingRow == null && !this.isSupportPage() && !this.isShaderPage()) {
            int rowTop = this.ctrl.rowsTop(this.layout, this.options, this.search, this.category);
            Row hoveredRow = VideoSettingsController.rowAt(this.shownRows(), this.layout,
                rowTop, this.scroll, mouseX, mouseY);
            if (hoveredRow != null && hoveredRow.tooltipKey != null) {
                Dx12GlassUi.drawTooltip(graphics, this.font,
                    Component.translatable(hoveredRow.tooltipKey),
                    hoveredRow.impact, chinese, mouseX, mouseY, this.width, this.height);
            }
        }
    }

    private void updateMaxScroll() {
        int pitch = VideoSettingsLayout.ROW_PITCH;
        int gap = VideoSettingsLayout.ROW_GAP;
        if (this.isSupportPage()) {
            int listTop = VideoSettingsCapabilities.supportListTop(
                this.font, this.capabilities(), this.layout, this.isChinese());
            int visible = Math.max(0, this.layout.listBottom - listTop);
            int count = VideoSettingsCapabilities.supportEntries(this.capabilities(), this.isChinese()).size();
            this.maxScroll = Math.max(0, count * pitch - gap - visible);
        } else if (this.isShaderPage()) {
            this.maxScroll = 0;
        } else {
            int rowTop = this.ctrl.rowsTop(this.layout, this.options, this.search, this.category);
            int visible = Math.max(0, this.layout.listBottom - rowTop);
            this.maxScroll = Math.max(0, this.shownRows().size() * pitch - gap - visible);
        }
        this.scroll = Mth.clamp(this.scroll, 0, this.maxScroll);
    }

    private void drawContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean chinese) {
        this.renderer.beginTabSlide(graphics);
        var pose = graphics.pose();

        if (this.isSupportPage()) {
            VideoSettingsCapabilities.drawSupportPage(graphics, this.font, this.layout,
                this.palette, this.capabilities(), this.category, this.scroll, this.maxScroll, chinese);
            pose.popMatrix();
            return;
        }
        if (this.isShaderPage()) {
            this.renderer.drawShaderPage(graphics, this.font, this.layout, this.palette,
                this.category, mouseX, mouseY, chinese);
            pose.popMatrix();
            return;
        }

        String ngx = this.ctrl.showsNgxStatusLine(this.search, this.category) ? this.ctrl.ngxStatusLine() : null;
        String xess = this.ctrl.showsXessStatusLine(this.search, this.category) ? this.ctrl.xessStatusLine() : null;
        String reflex = this.ctrl.showsReflexStatusLine(this.search, this.category) ? this.ctrl.reflexStatusLine() : null;
        this.renderer.drawContentHeader(graphics, this.font, this.layout, this.palette,
            this.category, this.search, chinese,
            this.options.isRestartRequiredToApplyVideoSettings(), ngx, xess, reflex);

        int rowTop = this.ctrl.rowsTop(this.layout, this.options, this.search, this.category);
        this.renderer.drawRows(graphics, this.font, this.layout, this.palette,
            this.shownRows(), rowTop, this.scroll, mouseX, mouseY);
        pose.popMatrix();

        this.layout.drawScrollBar(graphics, rowTop, this.scroll, this.maxScroll);
    }

    // ------------------------------------------------------------------
    // 鼠标 / 键盘
    // ------------------------------------------------------------------

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mx = event.x();
        double my = event.y();
        if (!VideoSettingsController.isPrimaryClick(event)) {
            return super.mouseClicked(event, doubleClick);
        }
        VideoSettingsLayout lay = this.layout;
        if (VideoSettingsLayout.isInside(mx, my, lay.searchX, lay.searchY, lay.searchW, lay.searchH)) {
            this.searchFocused = true;
            return true;
        }
        this.searchFocused = false;

        int s = VideoSettingsLayout.CLOSE_SIZE;
        if (VideoSettingsLayout.isInside(mx, my, lay.themeX, lay.closeY, s, s)) {
            Dx12GlassUi.toggleTheme();
            VideoSettingsController.playClick(this.minecraft);
            return true;
        }
        if (VideoSettingsLayout.isInside(mx, my, lay.accentX, lay.closeY, s, s)) {
            Dx12GlassUi.cycleAccent();
            VideoSettingsController.playClick(this.minecraft);
            return true;
        }
        if (VideoSettingsLayout.isInside(mx, my, lay.closeX, lay.closeY, s, s)
            || VideoSettingsLayout.isInside(mx, my, lay.doneX, lay.doneY, lay.doneW, lay.doneH)) {
            this.onClose();
            return true;
        }
        if (VideoSettingsLayout.isInside(mx, my, lay.applyX, lay.applyY, lay.applyW, lay.applyH)) {
            this.options.save();
            return true;
        }

        if (this.search.isEmpty()) {
            Category hit = VideoSettingsController.navCategoryAt(lay, mx, my);
            if (hit != null) {
                if (hit != this.category) {
                    this.renderer.tabAnim.snap(0f);
                    this.renderer.tabAnim.target(1f, Dx12GlassUi.ANIM_NORMAL);
                }
                this.category = hit;
                this.scroll = 0;
                VideoSettingsController.playClick(this.minecraft);
                if (hit == Category.SHADERS) {
                    this.minecraft.setScreenAndShow(new Dx12ShaderPackScreen(this));
                }
                return true;
            }
        }

        if (this.isShaderPage() && VideoSettingsLayout.isInside(mx, my,
            lay.shaderButtonX, lay.shaderButtonY, lay.shaderButtonW, lay.shaderButtonH)) {
            this.minecraft.setScreenAndShow(new Dx12ShaderPackScreen(this));
            return true;
        }

        int rowTop = this.ctrl.rowsTop(lay, this.options, this.search, this.category);
        Row row = VideoSettingsController.rowAt(this.shownRows(), lay, rowTop, this.scroll, mx, my);
        return VideoSettingsController.handleRowClick(row, mx, lay, this.font,
            this.minecraft, r -> this.draggingRow = r);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (this.draggingRow != null && VideoSettingsController.isPrimaryClick(event)) {
            this.draggingRow.setValueFromMouse(this.layout, this.font, event.x());
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (this.draggingRow != null) {
            this.draggingRow = null;
            this.options.save();
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
        VideoSettingsLayout lay = this.layout;
        if (VideoSettingsLayout.isInside(x, y, lay.contentX, lay.contentY, lay.contentW, lay.contentH)) {
            this.scroll = VideoSettingsController.clampScroll(this.scroll, this.maxScroll, scrollY);
            return true;
        }
        return super.mouseScrolled(x, y, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (this.searchFocused) {
            if (event.isEscape()) {
                this.search = "";
                this.searchFocused = false;
                this.scroll = 0;
                return true;
            }
            if (event.key() == 259 && !this.search.isEmpty()) {
                this.search = this.search.substring(0, this.search.length() - 1);
                this.scroll = 0;
                return true;
            }
            if (event.key() == 257 || event.key() == 335) {
                this.searchFocused = false;
                return true;
            }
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
