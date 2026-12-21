package com.xgdt.dx12.gui;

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
 * 光影包设置界面的渲染器与行级缓动状态。
 */
final class ShaderPackRenderer {
    private static final long ANIM_FAST = Dx12GlassUi.ANIM_FAST;

    // ---- 玻璃配色：由 Dx12GlassUi 按当前深色 / 浅色主题实时提供 ----
    private int text;
    private int textDim;
    private int textMuted;
    private int accent;
    private int rowBg;
    private int rowBgHover;
    private int panelTop;
    private int panelBottom;
    private int navTop;
    private int navBottom;
    private int shadow;

    /** 每一行（光影包 / 设置项）的悬停与开关缓动。 */
    private final Map<Integer, Dx12GlassUi.Anim> packAnims = new HashMap<>();
    private final Map<Integer, Dx12GlassUi.Anim> settingAnims = new HashMap<>();
    private final Map<Integer, Dx12GlassUi.Anim> settingSwitchAnims = new HashMap<>();
    private final Dx12GlassUi.Anim enabledAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim reloadAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim folderAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim doneAnim = new Dx12GlassUi.Anim();

    /** 每帧把 Dx12GlassUi 的当前主题配色同步到本界面（支持运行时切换主题与强调色）。 */
    void refreshPalette() {
        this.text = Dx12GlassUi.text();
        this.textDim = Dx12GlassUi.textDim();
        this.textMuted = Dx12GlassUi.textMuted();
        this.accent = Dx12GlassUi.accent();
        this.rowBg = Dx12GlassUi.rowBg();
        this.rowBgHover = Dx12GlassUi.rowBgHover();
        this.panelTop = Dx12GlassUi.panelTop();
        this.panelBottom = Dx12GlassUi.panelBottom();
        this.navTop = Dx12GlassUi.navTop();
        this.navBottom = Dx12GlassUi.navBottom();
        this.shadow = Dx12GlassUi.shadow();
    }

    void drawPanels(GuiGraphicsExtractor graphics, ShaderPackLayout lay) {
        this.drawGlassPanel(graphics, lay.listX, lay.listY, lay.listW, lay.listH,
            this.navTop, this.navBottom);
        this.drawGlassPanel(graphics, lay.settingsX, lay.settingsY, lay.settingsW,
            lay.settingsH, this.panelTop, this.panelBottom);
    }

    void drawTopButtons(GuiGraphicsExtractor graphics, ShaderPackLayout lay,
                        int mouseX, int mouseY) {
        int s = ShaderPackLayout.CLOSE_SIZE;
        boolean themeHovered = ShaderPackLayout.isInside(mouseX, mouseY, lay.themeX, lay.closeY, s, s);
        Dx12GlassUi.drawThemeButton(graphics, lay.themeX, lay.closeY, s, themeHovered);
        boolean accentHovered = ShaderPackLayout.isInside(mouseX, mouseY, lay.accentX, lay.closeY, s, s);
        Dx12GlassUi.drawAccentButton(graphics, lay.accentX, lay.closeY, s, accentHovered);

        boolean closeHovered = ShaderPackLayout.isInside(mouseX, mouseY, lay.closeX, lay.closeY, s, s);
        Dx12GlassUi.roundedRect(graphics, lay.closeX, lay.closeY, s, s, s / 2,
            Dx12GlassUi.onSurface(closeHovered ? 0.16f : 0.06f));
        int color = closeHovered ? this.text : this.textDim;
        int cx = lay.closeX + s / 2;
        int cy = lay.closeY + s / 2;
        for (int i = 0; i < 8; i++) {
            graphics.fill(cx - 4 + i, cy - 4 + i, cx - 3 + i, cy - 3 + i, color);
            graphics.fill(cx + 3 - i, cy - 4 + i, cx + 4 - i, cy - 3 + i, color);
        }
    }

    void drawPacks(GuiGraphicsExtractor graphics, Font font, ShaderPackLayout lay,
                   ShaderPackManager manager, List<ShaderPackManager.PackEntry> packs,
                   int mouseX, int mouseY, boolean chinese) {
        graphics.text(font, chinese ? "光影包" : "Shader Packs",
            lay.listX + ShaderPackLayout.PANEL_PADDING,
            lay.listY + ShaderPackLayout.PANEL_PADDING + 2, this.text);

        int rowX = lay.listX + 12;
        int rowW = lay.listW - 24;
        int rowRight = rowX + rowW;

        graphics.enableScissor(lay.listX, lay.packTop, lay.listX + lay.listW, lay.packBottom);
        int y = lay.packTop - lay.packScroll;

        // 第 0 行：关闭光影
        boolean offSelected = manager.activeId().isEmpty();
        this.drawPackRow(graphics, font, lay, 0, chinese ? "关闭（原版画面）" : "Off (Vanilla)",
            chinese ? "不加载任何光影" : "No shader pack", rowX, y, rowRight, offSelected,
            offSelected, true, mouseX, mouseY);
        y += ShaderPackLayout.PACK_PITCH;

        for (int i = 0; i < packs.size(); i++) {
            ShaderPackManager.PackEntry entry = packs.get(i);
            boolean selected = entry.id().equalsIgnoreCase(manager.activeId());
            String detail = entry.valid()
                ? (entry.passCount() + (chinese ? " 个 pass" : " passes"))
                : (chinese ? "无效" : "Invalid");
            this.drawPackRow(graphics, font, lay, i + 1, entry.name(), detail, rowX, y, rowRight,
                selected, entry.valid(), selected, mouseX, mouseY);
            y += ShaderPackLayout.PACK_PITCH;
        }
        graphics.disableScissor();

        if (packs.isEmpty() && lay.packTop + ShaderPackLayout.PACK_PITCH < lay.packBottom) {
            graphics.text(font,
                chinese ? "把光影 .zip 放进 shaderpacks/" : "Put .zip packs in shaderpacks/",
                rowX + 2, lay.packTop + ShaderPackLayout.PACK_PITCH + 6, this.textDim);
        }

        drawScrollBar(graphics, lay.listX + lay.listW - 9, lay.packTop,
            lay.packBottom - lay.packTop, lay.packScroll, lay.packMaxScroll);
    }

    private void drawPackRow(GuiGraphicsExtractor graphics, Font font, ShaderPackLayout lay,
                             int index, String name, String detail, int x, int y, int rowRight,
                             boolean selected, boolean valid, boolean clickable,
                             int mouseX, int mouseY) {
        boolean hovered = clickable
            && ShaderPackLayout.isInside(mouseX, mouseY, x, Math.max(y, lay.packTop),
                rowRight - x, ShaderPackLayout.PACK_ROW_HEIGHT)
            && mouseY >= lay.packTop && mouseY < lay.packBottom;
        Dx12GlassUi.Anim anim = this.packAnims.computeIfAbsent(index,
            key -> new Dx12GlassUi.Anim());
        float hover = anim.target(hovered ? 1f : 0f, ANIM_FAST);

        int bg = selected
            ? Dx12GlassUi.alphaMul(this.accent, 0.16f + 0.06f * hover)
            : Dx12GlassUi.lerpColor(this.rowBg, this.rowBgHover, hover);
        Dx12GlassUi.roundedRect(graphics, x, y, rowRight - x, ShaderPackLayout.PACK_ROW_HEIGHT,
            ShaderPackLayout.ROW_RADIUS, bg);

        int textColor = valid
            ? (selected ? this.accent : Dx12GlassUi.lerpColor(this.textDim, this.text, hover))
            : 0xFFE05C5C;
        graphics.text(font, name, x + ShaderPackLayout.CONTROL_RIGHT_PADDING, y + 8, textColor);
        graphics.text(font, detail, x + ShaderPackLayout.CONTROL_RIGHT_PADDING,
            y + 8 + font.lineHeight + 3, selected ? this.text : this.textDim);
    }

    void drawSettings(GuiGraphicsExtractor graphics, Font font, ShaderPackLayout lay,
                      ShaderPackManager manager, List<ShaderPack.Setting> settings,
                      int mouseX, int mouseY, boolean chinese) {
        ShaderPack pack = manager.activePack();
        int textX = lay.settingsX + ShaderPackLayout.PANEL_PADDING;
        int textW = lay.settingsW - ShaderPackLayout.PANEL_PADDING * 2;
        int y = lay.settingsY + ShaderPackLayout.PANEL_PADDING;
        graphics.text(font,
            Component.literal(pack == null
                ? (chinese ? "未启用光影" : "Shader packs disabled")
                : pack.displayName()),
            textX, y, this.text);
        y += font.lineHeight + 4;

        if (pack == null) {
            graphics.text(font,
                Component.literal(chinese ? "在左侧选择一个光影包。" : "Select a shader pack on the left."),
                textX, y, this.textDim);
            y += font.lineHeight + 6;
            String error = manager.lastError();
            if (error != null && !error.isEmpty()) {
                for (String line : ShaderPackLayout.wrap(font, error, textW)) {
                    graphics.text(font, Component.literal(line), textX, y, 0xFFE05C5C);
                    y += font.lineHeight + 1;
                }
            }
            return;
        }

        String meta = ShaderPackLayout.metaLine(pack);
        if (!meta.isEmpty()) {
            graphics.text(font, Component.literal(meta), textX, y, this.textDim);
            y += font.lineHeight + 2;
        }
        for (String line : ShaderPackLayout.wrap(font, pack.description(), textW)) {
            graphics.text(font, Component.literal(line), textX, y, this.textDim);
            y += font.lineHeight + 1;
        }

        int listTop = lay.settingsTop(font, manager);
        int listBottom = lay.settingsBottom();
        int rowX = lay.settingsX + 12;
        int rowRight = lay.settingsX + lay.settingsW - 12;

        if (settings.isEmpty()) {
            graphics.text(font,
                Component.literal(chinese ? "该光影包没有可调选项" : "This shader pack has no options"),
                textX, listTop + 6, this.textDim);
            return;
        }

        graphics.enableScissor(lay.settingsX, listTop, lay.settingsX + lay.settingsW, listBottom);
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

        drawScrollBar(graphics, lay.settingsX + lay.settingsW - 9, listTop,
            listBottom - listTop, lay.settingScroll, lay.settingMaxScroll);
    }

    private void drawSettingRow(GuiGraphicsExtractor graphics, Font font, ShaderPack.Setting setting,
                                int index, int x, int y, int rowRight, boolean hovered) {
        // 悬停缓动（160ms）：整行底色在两层极低透明度之间平滑过渡。
        Dx12GlassUi.Anim anim = this.settingAnims.computeIfAbsent(index,
            key -> new Dx12GlassUi.Anim());
        float hover = anim.target(hovered ? 1f : 0f, ANIM_FAST);
        Dx12GlassUi.roundedRect(graphics, x, y, rowRight - x, ShaderPackLayout.SETTING_ROW_HEIGHT,
            ShaderPackLayout.ROW_RADIUS, Dx12GlassUi.lerpColor(this.rowBg, this.rowBgHover, hover));

        int textY = y + (ShaderPackLayout.SETTING_ROW_HEIGHT - font.lineHeight) / 2;
        graphics.text(font, setting.name(), x + ShaderPackLayout.CONTROL_RIGHT_PADDING, textY, this.text);

        int controlRight = rowRight - ShaderPackLayout.CONTROL_RIGHT_PADDING;
        if (setting.isBoolean()) {
            this.drawSettingSwitch(graphics, setting, index, controlRight, y);
            return;
        }

        // 滑块常显，悬停时轨道 / 填充 / thumb 缓动提亮，不再瞬间闪现。
        String value = ShaderPackLayout.formatNumber(setting.numericValue());
        int valueW = font.width(value);
        int valueX = controlRight - valueW;
        graphics.text(font, value, valueX, textY, this.text);

        int sliderX = valueX - ShaderPackLayout.VALUE_GAP - ShaderPackLayout.SLIDER_WIDTH;
        int trackY = y + (ShaderPackLayout.SETTING_ROW_HEIGHT - ShaderPackLayout.SLIDER_TRACK_HEIGHT) / 2;
        float frac = Mth.clamp((float) ShaderPackLayout.fraction(setting), 0f, 1f);
        Dx12GlassUi.roundedRect(graphics, sliderX, trackY, ShaderPackLayout.SLIDER_WIDTH,
            ShaderPackLayout.SLIDER_TRACK_HEIGHT, ShaderPackLayout.SLIDER_TRACK_HEIGHT / 2,
            Dx12GlassUi.lerpColor(Dx12GlassUi.onSurface(0.2f), Dx12GlassUi.onSurface(0.36f), hover));

        int fillW = (int) (frac * ShaderPackLayout.SLIDER_WIDTH);
        if (fillW > 0) {
            Dx12GlassUi.roundedRect(graphics, sliderX, trackY,
                Math.max(ShaderPackLayout.SLIDER_TRACK_HEIGHT, fillW),
                ShaderPackLayout.SLIDER_TRACK_HEIGHT, ShaderPackLayout.SLIDER_TRACK_HEIGHT / 2,
                Dx12GlassUi.lerpColor(Dx12GlassUi.alphaMul(this.accent, 0.6f), this.accent, hover));
        }

        int travel = ShaderPackLayout.SLIDER_WIDTH - ShaderPackLayout.SLIDER_THUMB_SIZE;
        int thumbX = sliderX + (int) (frac * travel);
        int thumbY = y + (ShaderPackLayout.SETTING_ROW_HEIGHT - ShaderPackLayout.SLIDER_THUMB_SIZE) / 2;
        Dx12GlassUi.roundedRect(graphics, thumbX, thumbY, ShaderPackLayout.SLIDER_THUMB_SIZE,
            ShaderPackLayout.SLIDER_THUMB_SIZE, ShaderPackLayout.SLIDER_THUMB_SIZE / 2,
            Dx12GlassUi.lerpColor(Dx12GlassUi.alphaMul(this.text, 0.78f), this.text, hover));
    }

    /** 开关：胶囊轨道 + 圆形 knob，选中时 knob 缓动滑向右侧。 */
    private void drawSettingSwitch(GuiGraphicsExtractor graphics, ShaderPack.Setting setting,
                                   int index, int controlRight, int rowY) {
        boolean checked = setting.numericValue() != 0.0f;
        Dx12GlassUi.Anim anim = this.settingSwitchAnims.computeIfAbsent(index,
            key -> new Dx12GlassUi.Anim());
        float t = anim.target(checked ? 1f : 0f, ANIM_FAST);
        int x = controlRight - ShaderPackLayout.SWITCH_WIDTH;
        int y = rowY + (ShaderPackLayout.SETTING_ROW_HEIGHT - ShaderPackLayout.SWITCH_HEIGHT) / 2;
        Dx12GlassUi.roundedRect(graphics, x, y, ShaderPackLayout.SWITCH_WIDTH,
            ShaderPackLayout.SWITCH_HEIGHT, ShaderPackLayout.SWITCH_HEIGHT / 2,
            Dx12GlassUi.lerpColor(Dx12GlassUi.onSurface(0.2f), this.accent, t));

        int knob = ShaderPackLayout.SWITCH_HEIGHT - 6;
        int travel = ShaderPackLayout.SWITCH_WIDTH - knob - 6;
        int knobX = x + 3 + (int) (t * travel);
        Dx12GlassUi.roundedRect(graphics, knobX, y + 3, knob, knob, knob / 2, this.text);
    }

    void drawFooter(GuiGraphicsExtractor graphics, Font font, ShaderPackLayout lay,
                    ShaderPackManager manager, int mouseX, int mouseY, boolean chinese) {
        boolean enabled = manager.isEnabled();
        String label = chinese
            ? (enabled ? "启用光影：开" : "启用光影：关")
            : (enabled ? "Shaders: ON" : "Shaders: OFF");
        float hover = this.enabledAnim.target(
            ShaderPackLayout.isInside(mouseX, mouseY, lay.enabledX, lay.enabledY,
                lay.enabledW, lay.enabledH) ? 1f : 0f, ANIM_FAST);
        int bg = Dx12GlassUi.lerpColor(Dx12GlassUi.onSurface(0.10f + 0.05f * hover),
            this.accent, enabled ? 0.85f : hover);
        this.drawButton(graphics, font, label, lay.enabledX, lay.enabledY, lay.enabledW,
            lay.enabledH, bg, enabled ? 0xFF0A0F14 : Dx12GlassUi.lerpColor(this.text, 0xFF0A0F14, hover));

        this.drawButton(graphics, font, this.reloadAnim, chinese ? "重新加载" : "Reload",
            lay.reloadX, lay.reloadY, lay.reloadW, lay.reloadH, mouseX, mouseY);
        this.drawButton(graphics, font, this.folderAnim, chinese ? "打开文件夹" : "Open Folder",
            lay.folderX, lay.folderY, lay.folderW, lay.folderH, mouseX, mouseY);
        this.drawButton(graphics, font, this.doneAnim, CommonComponents.GUI_DONE.getString(),
            lay.doneX, lay.doneY, lay.doneW, lay.doneH, mouseX, mouseY);
    }

    private void drawButton(GuiGraphicsExtractor graphics, Font font, Dx12GlassUi.Anim anim,
                            String label, int x, int y, int w, int h, int mouseX, int mouseY) {
        float hover = anim.target(
            ShaderPackLayout.isInside(mouseX, mouseY, x, y, w, h) ? 1f : 0f, ANIM_FAST);
        int bg = Dx12GlassUi.lerpColor(Dx12GlassUi.onSurface(0.10f + 0.05f * hover),
            this.accent, hover);
        this.drawButton(graphics, font, label, x, y, w, h, bg,
            Dx12GlassUi.lerpColor(this.text, 0xFF0A0F14, hover));
    }

    private void drawButton(GuiGraphicsExtractor graphics, Font font, String label, int x, int y,
                            int w, int h, int bg, int textColor) {
        int radius = Math.min(ShaderPackLayout.PANEL_RADIUS, h / 2);
        Dx12GlassUi.roundedRect(graphics, x, y, w, h, radius, bg);
        graphics.centeredText(font, label, x + w / 2, y + (h - font.lineHeight) / 2, textColor);
    }

    /** 竖直滚动条：圆角轨道 + 圆角滑块。 */
    private static void drawScrollBar(GuiGraphicsExtractor graphics, int barX, int barTop,
                                      int barHeight, int scroll, int maxScroll) {
        if (maxScroll <= 0 || barHeight <= 0) {
            return;
        }
        int barW = 6;
        Dx12GlassUi.roundedRect(graphics, barX, barTop, barW, barHeight, barW / 2,
            Dx12GlassUi.onSurface(0.12f));
        int thumbHeight = Math.max(24, barHeight * barHeight / (barHeight + maxScroll));
        int thumbY = barTop + (barHeight - thumbHeight) * scroll / maxScroll;
        Dx12GlassUi.roundedRect(graphics, barX, thumbY, barW, thumbHeight, barW / 2,
            Dx12GlassUi.onSurface(0.6f));
    }

    /** 一块带柔和投影的玻璃面板（半透明纵向渐变）。 */
    private void drawGlassPanel(GuiGraphicsExtractor graphics, int x, int y, int w, int h,
                                int topColor, int bottomColor) {
        Dx12GlassUi.roundedRect(graphics, x - 2, y + 6, w + 4, h,
            ShaderPackLayout.PANEL_RADIUS + 4, this.shadow);
        Dx12GlassUi.roundedGradient(graphics, x, y, w, h,
            ShaderPackLayout.PANEL_RADIUS, topColor, bottomColor);
    }
}
