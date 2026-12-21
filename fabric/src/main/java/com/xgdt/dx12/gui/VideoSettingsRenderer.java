package com.xgdt.dx12.gui;

import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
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
import net.minecraft.util.Mth;

/**
 * 视频设置界面的渲染器：顶部栏、左侧导航、选项行/滑块/开关、光影页与页脚按钮。
 */
final class VideoSettingsRenderer {
    private static final long ANIM_FAST = Dx12GlassUi.ANIM_FAST;
    private static final long ANIM_NORMAL = Dx12GlassUi.ANIM_NORMAL;

    /** Tab 切换时内容区的滑动位移动画（0→1，easeOutCubic）。 */
    final Dx12GlassUi.Anim tabAnim = new Dx12GlassUi.Anim();
    /** 左侧导航每个分组的悬停 / 选中缓动。 */
    private final Map<Category, Dx12GlassUi.Anim> navAnims = new HashMap<>();
    /** 底部按钮与光影页按钮的悬停缓动。 */
    private final Dx12GlassUi.Anim applyAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim doneAnim = new Dx12GlassUi.Anim();
    private final Dx12GlassUi.Anim shaderAnim = new Dx12GlassUi.Anim();

    void drawTopBar(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                    VideoSettingsPalette pal, String search, boolean searchFocused,
                    int mouseX, int mouseY) {
        // 搜索框：胶囊圆角 + 聚焦光晕（无硬边框）。
        int radius = lay.searchH / 2;
        if (searchFocused) {
            Dx12GlassUi.roundedRect(graphics, lay.searchX - 2, lay.searchY - 2,
                lay.searchW + 4, lay.searchH + 4, radius + 2,
                Dx12GlassUi.alphaMul(pal.accent, 0.22f));
        }
        Dx12GlassUi.roundedRect(graphics, lay.searchX, lay.searchY, lay.searchW, lay.searchH,
            radius, searchFocused ? pal.fieldBgFocus : pal.fieldBg);

        int iconX = lay.searchX + 14;
        int iconY = lay.searchY + lay.searchH / 2 - 2;
        int iconColor = searchFocused ? pal.text : pal.textDim;
        Dx12GlassUi.roundedRect(graphics, iconX - 4, iconY - 4, 9, 9, 5, iconColor);
        graphics.fill(iconX + 4, iconY + 4, iconX + 8, iconY + 6, iconColor);

        String text = search.isEmpty() ? "Search options..." : search;
        int textColor = search.isEmpty() ? pal.textMuted : pal.text;
        int textY = lay.searchY + (lay.searchH - font.lineHeight) / 2;
        graphics.text(font, text, lay.searchX + 26, textY, textColor);
        if (searchFocused && (System.currentTimeMillis() / 500L) % 2L == 0L) {
            int caretX = lay.searchX + 26 + font.width(text);
            graphics.fill(caretX, lay.searchY + 8, caretX + 1,
                lay.searchY + lay.searchH - 8, pal.text);
        }

        // 右上角：主题切换 + 强调色 + 圆角关闭按钮。
        int s = VideoSettingsLayout.CLOSE_SIZE;
        boolean themeHovered = VideoSettingsLayout.isInside(mouseX, mouseY, lay.themeX, lay.closeY, s, s);
        Dx12GlassUi.drawThemeButton(graphics, lay.themeX, lay.closeY, s, themeHovered);
        boolean accentHovered = VideoSettingsLayout.isInside(mouseX, mouseY, lay.accentX, lay.closeY, s, s);
        Dx12GlassUi.drawAccentButton(graphics, lay.accentX, lay.closeY, s, accentHovered);

        boolean closeHovered = VideoSettingsLayout.isInside(mouseX, mouseY, lay.closeX, lay.closeY, s, s);
        Dx12GlassUi.roundedRect(graphics, lay.closeX, lay.closeY, s, s, s / 2,
            Dx12GlassUi.onSurface(closeHovered ? 0.16f : 0.06f));
        int color = closeHovered ? pal.text : pal.textDim;
        int cx = lay.closeX + s / 2;
        int cy = lay.closeY + s / 2;
        for (int i = 0; i < 8; i++) {
            graphics.fill(cx - 4 + i, cy - 4 + i, cx - 3 + i, cy - 3 + i, color);
            graphics.fill(cx + 3 - i, cy - 4 + i, cx + 4 - i, cy - 3 + i, color);
        }
    }

    void drawNav(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                 VideoSettingsPalette pal, Category activeCategory, String search,
                 int mouseX, int mouseY, boolean chinese) {
        int itemX = lay.navX + 10;
        int itemW = lay.navW - 20;
        int itemY = lay.navItemTop();
        for (Category cat : Category.values()) {
            boolean selected = search.isEmpty() && cat == activeCategory;
            boolean hovered = VideoSettingsLayout.isInside(mouseX, mouseY, itemX, itemY,
                itemW, VideoSettingsLayout.NAV_ITEM_HEIGHT);
            Dx12GlassUi.Anim anim = this.navAnims.computeIfAbsent(cat,
                key -> new Dx12GlassUi.Anim());
            float hover = anim.target(hovered && !selected ? 1f : 0f, ANIM_FAST);
            int bg = selected
                ? Dx12GlassUi.alphaMul(pal.accent, 0.16f + 0.06f * hover)
                : Dx12GlassUi.onSurface(0.045f + 0.05f * hover);
            // 胶囊卡片：16px 圆角，选中态用极低透明度底色差而非硬竖条。
            Dx12GlassUi.roundedRect(graphics, itemX, itemY, itemW,
                VideoSettingsLayout.NAV_ITEM_HEIGHT, 16, bg);
            int textColor = selected ? pal.accent : Dx12GlassUi.lerpColor(pal.textDim, pal.text, hover);
            graphics.text(font, cat.label(chinese), itemX + 14,
                itemY + (VideoSettingsLayout.NAV_ITEM_HEIGHT - font.lineHeight) / 2, textColor);
            itemY += VideoSettingsLayout.NAV_ITEM_HEIGHT + VideoSettingsLayout.NAV_ITEM_GAP;
        }
    }

    void drawContentHeader(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                           VideoSettingsPalette pal, Category category, String search,
                           boolean chinese, boolean restart,
                           String ngxLine, String xessLine, String reflexLine) {
        int titleX = lay.contentX + VideoSettingsLayout.PANEL_PADDING;
        Component title = search.isEmpty()
            ? category.label(chinese)
            : Component.literal("Search: " + search);
        graphics.text(font, title, titleX, lay.contentY + 20, pal.text);

        int statusY = lay.contentY + 34;
        if (restart) {
            graphics.text(font, Component.translatable("options.restartRequired"),
                titleX, statusY, 0xFFFFD37A);
            statusY += 14;
        }
        if (ngxLine != null) {
            graphics.text(font, Component.literal(ngxLine), titleX, statusY, pal.textDim);
            statusY += 14;
        }
        if (xessLine != null) {
            graphics.text(font, Component.literal(xessLine), titleX, statusY, pal.textDim);
            statusY += 14;
        }
        if (reflexLine != null) {
            graphics.text(font, Component.literal(reflexLine), titleX, statusY, pal.textDim);
        }
    }

    int beginTabSlide(GuiGraphicsExtractor graphics) {
        this.tabAnim.target(1f, ANIM_NORMAL);
        float slide = 1f - this.tabAnim.value();
        int shift = (int) (slide * 16f);
        var pose = graphics.pose();
        pose.pushMatrix();
        pose.translate(shift, 0f);
        return shift;
    }

    void drawRows(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                  VideoSettingsPalette pal, List<Row> shown, int rowTop, int scroll,
                  int mouseX, int mouseY) {
        int rowX = lay.contentX + 12;
        int rowW = lay.contentW - 24;
        int rowRight = rowX + rowW;

        graphics.enableScissor(lay.contentX, rowTop, lay.contentX + lay.contentW, lay.listBottom);
        for (int i = 0; i < shown.size(); i++) {
            Row row = shown.get(i);
            int y = rowTop + i * VideoSettingsLayout.ROW_PITCH - scroll;
            if (y + VideoSettingsLayout.ROW_HEIGHT <= rowTop || y >= lay.listBottom) {
                continue;
            }
            boolean hovered = VideoSettingsLayout.isInside(mouseX, mouseY, rowX,
                Math.max(y, rowTop), rowW, VideoSettingsLayout.ROW_HEIGHT)
                && mouseY >= rowTop && mouseY < lay.listBottom;
            this.drawRow(graphics, font, pal, row, rowX, y, rowRight, hovered);
        }
        graphics.disableScissor();
    }

    void drawShaderPage(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                        VideoSettingsPalette pal, Category category,
                        int mouseX, int mouseY, boolean chinese) {
        int centerX = lay.contentX + lay.contentW / 2;
        int titleX = lay.contentX + VideoSettingsLayout.PANEL_PADDING;
        graphics.text(font, category.label(chinese), titleX, lay.contentY + 20, pal.text);

        ShaderPackManager manager = ShaderPackManager.getInstance();
        ShaderPack pack = manager.activePack();
        String status;
        if (!manager.isEnabled() || pack == null) {
            status = chinese ? "光影：已关闭" : "Shaders: Disabled";
        } else {
            status = (chinese ? "当前光影：" : "Active pack: ") + pack.displayName()
                + "  (" + pack.manifest().passes().size() + (chinese ? " 个 pass)" : " passes)");
        }
        graphics.text(font, Component.literal(status), titleX, lay.contentY + 34,
            manager.isEnabled() && pack != null ? pal.accent : pal.textDim);

        this.drawButton(graphics, font, pal, this.shaderAnim,
            chinese ? "打开光影设置…" : "Open Shader Pack Settings...",
            lay.shaderButtonX, lay.shaderButtonY, lay.shaderButtonW, lay.shaderButtonH,
            VideoSettingsLayout.isInside(mouseX, mouseY, lay.shaderButtonX, lay.shaderButtonY,
                lay.shaderButtonW, lay.shaderButtonH));

        String hint = chinese
            ? "光影包（.zip）放在 shaderpacks/ 目录，支持 Iris 风格的 shaders.properties。"
            : "Shader packs (.zip) live in shaderpacks/ and use Iris-style shaders.properties.";
        int y = lay.shaderButtonY + lay.shaderButtonH + 12;
        for (String line : VideoSettingsLayout.wrapText(font, hint, Math.max(80, lay.contentW - 20))) {
            graphics.centeredText(font, Component.literal(line), centerX, y, pal.textDim);
            y += font.lineHeight + 1;
        }
    }

    private void drawRow(GuiGraphicsExtractor graphics, Font font, VideoSettingsPalette pal,
                         Row row, int x, int y, int rowRight, boolean hovered) {
        boolean enabled = row.enabled();
        // 悬停缓动（160ms）：整行底色在极低透明度的两层之间平滑过渡。
        float hover = row.hoverAnim.target(hovered && enabled ? 1f : 0f, ANIM_FAST);
        Dx12GlassUi.roundedRect(graphics, x, y, rowRight - x, VideoSettingsLayout.ROW_HEIGHT,
            VideoSettingsLayout.ROW_RADIUS, Dx12GlassUi.lerpColor(pal.rowBg, pal.rowBgHover, hover));

        int textY = y + (VideoSettingsLayout.ROW_HEIGHT - font.lineHeight) / 2;
        int labelX = x + VideoSettingsLayout.CONTROL_RIGHT_PADDING;
        graphics.text(font, row.label, labelX, textY, enabled ? pal.text : pal.textMuted);

        int controlRight = rowRight - VideoSettingsLayout.CONTROL_RIGHT_PADDING;
        if (row.impact != null) {
            int dotX = labelX + font.width(row.label) + 7;
            if (dotX + 6 < controlRight - 130) {
                int dotY = y + VideoSettingsLayout.ROW_HEIGHT / 2;
                int dotColor = enabled
                    ? row.impact.color(Dx12GlassUi.isDark())
                    : Dx12GlassUi.alphaMul(row.impact.color(Dx12GlassUi.isDark()), 0.4f);
                Dx12GlassUi.drawDisc(graphics, dotX, dotY, 2, dotColor);
            }
        }
        switch (row.kind) {
            case READONLY -> {
                Component value = VideoSettingsLayout.backendLabel();
                graphics.text(font, value, controlRight - font.width(value), textY, pal.textDim);
            }
            case BOOLEAN -> drawSwitch(graphics, pal, row, controlRight, y, enabled);
            case CYCLE -> {
                // 值做成胶囊 chip，用极低透明度底色差表达可点击，而非描边。
                Component value = row.valueText();
                int vw = font.width(value);
                int chipH = 22;
                int padX = 10;
                int chipW = vw + padX * 2;
                int chipX = controlRight - chipW;
                int chipY = y + (VideoSettingsLayout.ROW_HEIGHT - chipH) / 2;
                int chipBg = enabled
                    ? Dx12GlassUi.onSurface(0.07f + 0.06f * hover)
                    : Dx12GlassUi.onSurface(0.04f);
                Dx12GlassUi.roundedRect(graphics, chipX, chipY, chipW, chipH, chipH / 2, chipBg);
                graphics.text(font, value, chipX + padX, textY, enabled ? pal.text : pal.textMuted);
            }
            case SLIDER -> drawSlider(graphics, font, pal, row, controlRight, y, textY, hover, enabled);
        }
    }

    /** 滑块：圆角轨道 + 圆角填充 + 圆形 thumb；悬停时整体提亮（缓动），不再瞬间闪现。 */
    private static void drawSlider(GuiGraphicsExtractor graphics, Font font,
                                   VideoSettingsPalette pal, Row row, int controlRight,
                                   int rowY, int textY, float hover, boolean enabled) {
        Component value = row.valueText();
        int valueW = font.width(value);
        int valueX = controlRight - valueW;
        graphics.text(font, value, valueX, textY, enabled ? pal.text : pal.textMuted);

        int sliderX = valueX - VideoSettingsLayout.VALUE_GAP - VideoSettingsLayout.SLIDER_WIDTH;
        int trackY = rowY + (VideoSettingsLayout.ROW_HEIGHT - VideoSettingsLayout.SLIDER_TRACK_HEIGHT) / 2;
        float frac = Mth.clamp((float) row.sliderFraction(), 0f, 1f);

        int trackColor = enabled
            ? Dx12GlassUi.lerpColor(Dx12GlassUi.onSurface(0.2f), Dx12GlassUi.onSurface(0.36f), hover)
            : Dx12GlassUi.onSurface(0.13f);
        Dx12GlassUi.roundedRect(graphics, sliderX, trackY, VideoSettingsLayout.SLIDER_WIDTH,
            VideoSettingsLayout.SLIDER_TRACK_HEIGHT, VideoSettingsLayout.SLIDER_TRACK_HEIGHT / 2,
            trackColor);

        int fillW = (int) (frac * VideoSettingsLayout.SLIDER_WIDTH);
        if (fillW > 0) {
            int fillColor = enabled
                ? Dx12GlassUi.lerpColor(Dx12GlassUi.alphaMul(pal.accent, 0.6f), pal.accent, hover)
                : Dx12GlassUi.alphaMul(pal.accent, 0.35f);
            Dx12GlassUi.roundedRect(graphics, sliderX, trackY,
                Math.max(VideoSettingsLayout.SLIDER_TRACK_HEIGHT, fillW),
                VideoSettingsLayout.SLIDER_TRACK_HEIGHT, VideoSettingsLayout.SLIDER_TRACK_HEIGHT / 2,
                fillColor);
        }

        int travel = VideoSettingsLayout.SLIDER_WIDTH - VideoSettingsLayout.SLIDER_THUMB_SIZE;
        int thumbX = sliderX + (int) (frac * travel);
        int thumbY = rowY + (VideoSettingsLayout.ROW_HEIGHT - VideoSettingsLayout.SLIDER_THUMB_SIZE) / 2;
        int thumbColor = enabled
            ? Dx12GlassUi.lerpColor(Dx12GlassUi.alphaMul(pal.text, 0.78f), pal.text, hover)
            : Dx12GlassUi.alphaMul(pal.text, 0.5f);
        Dx12GlassUi.roundedRect(graphics, thumbX, thumbY, VideoSettingsLayout.SLIDER_THUMB_SIZE,
            VideoSettingsLayout.SLIDER_THUMB_SIZE, VideoSettingsLayout.SLIDER_THUMB_SIZE / 2,
            thumbColor);
    }

    /** 开关：胶囊轨道 + 圆形 knob，选中时 knob 缓动滑向右侧。 */
    private static void drawSwitch(GuiGraphicsExtractor graphics, VideoSettingsPalette pal,
                                   Row row, int controlRight, int rowY, boolean enabled) {
        boolean checked = (Boolean) row.option.get();
        float t = row.switchAnim.target(checked ? 1f : 0f, ANIM_FAST);
        int x = controlRight - VideoSettingsLayout.SWITCH_WIDTH;
        int y = rowY + (VideoSettingsLayout.ROW_HEIGHT - VideoSettingsLayout.SWITCH_HEIGHT) / 2;
        int trackColor = enabled
            ? Dx12GlassUi.lerpColor(Dx12GlassUi.onSurface(0.2f), pal.accent, t)
            : Dx12GlassUi.onSurface(0.08f);
        Dx12GlassUi.roundedRect(graphics, x, y, VideoSettingsLayout.SWITCH_WIDTH,
            VideoSettingsLayout.SWITCH_HEIGHT, VideoSettingsLayout.SWITCH_HEIGHT / 2, trackColor);

        int knob = VideoSettingsLayout.SWITCH_HEIGHT - 6;
        int travel = VideoSettingsLayout.SWITCH_WIDTH - knob - 6;
        int knobX = x + 3 + (int) (t * travel);
        Dx12GlassUi.roundedRect(graphics, knobX, y + 3, knob, knob, knob / 2,
            enabled ? pal.text : Dx12GlassUi.alphaMul(pal.text, 0.55f));
    }

    void drawFooter(GuiGraphicsExtractor graphics, Font font, VideoSettingsLayout lay,
                    VideoSettingsPalette pal, int mouseX, int mouseY) {
        this.drawButton(graphics, font, pal, this.applyAnim, "Apply",
            lay.applyX, lay.applyY, lay.applyW, lay.applyH,
            VideoSettingsLayout.isInside(mouseX, mouseY, lay.applyX, lay.applyY, lay.applyW, lay.applyH));
        this.drawButton(graphics, font, pal, this.doneAnim, CommonComponents.GUI_DONE.getString(),
            lay.doneX, lay.doneY, lay.doneW, lay.doneH,
            VideoSettingsLayout.isInside(mouseX, mouseY, lay.doneX, lay.doneY, lay.doneW, lay.doneH));
    }

    private void drawButton(GuiGraphicsExtractor graphics, Font font, VideoSettingsPalette pal,
                            Dx12GlassUi.Anim anim, String label, int x, int y, int w, int h,
                            boolean hovered) {
        float hover = anim.target(hovered ? 1f : 0f, ANIM_FAST);
        int radius = Math.min(VideoSettingsLayout.PANEL_RADIUS, h / 2);
        int bg = Dx12GlassUi.lerpColor(Dx12GlassUi.onSurface(0.10f + 0.05f * hover), pal.accent, hover);
        Dx12GlassUi.roundedRect(graphics, x, y, w, h, radius, bg);
        int textColor = Dx12GlassUi.lerpColor(pal.text, 0xFF0A0F14, hover);
        graphics.centeredText(font, label, x + w / 2, y + (h - font.lineHeight) / 2, textColor);
    }
}
