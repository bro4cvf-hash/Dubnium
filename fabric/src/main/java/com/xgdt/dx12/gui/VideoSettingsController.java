package com.xgdt.dx12.gui;

import com.xgdt.dx12.dx12.Dx12Backend;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
import com.xgdt.dx12.gui.VideoSettingsTypes.Row;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.Font;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.util.Mth;

/**
 * 视频设置界面的原生状态缓存（NGX / XeSS / Reflex）与鼠标点击分派逻辑。
 */
final class VideoSettingsController {
    /** 原生侧 NGX 状态一行文案；null = 尚未读取。 */
    private String ngxStatus;
    /** 原生侧 XeSS 状态一行文案；null = 尚未读取。 */
    private String xessStatus;
    /** 原生侧 Reflex 状态一行文案；显示页按 4Hz 刷新。 */
    private String reflexStatus = "";
    private long lastReflexStatusNs;

    void resetStatuses() {
        this.ngxStatus = null;
        this.xessStatus = null;
        this.lastReflexStatusNs = 0L;
    }

    void invalidateReflexStatus() {
        this.lastReflexStatusNs = 0L;
    }

    String reflexStatusLine() {
        long now = System.nanoTime();
        if (this.lastReflexStatusNs == 0L || now - this.lastReflexStatusNs >= 250_000_000L) {
            this.lastReflexStatusNs = now;
            String text = Dx12Backend.getReflexStatus();
            this.reflexStatus = text == null ? "" : text;
        }
        return this.reflexStatus;
    }

    boolean showsReflexStatusLine(String search, Category category) {
        return search.isEmpty() && category == Category.DISPLAY
            && !this.reflexStatusLine().isEmpty();
    }

    /** 原生侧 NGX 状态文案（只在首次进入页面时问一次 native，随后缓存）。 */
    String ngxStatusLine() {
        if (this.ngxStatus == null) {
            String text = "";
            if (Dx12Native.isLoaded()) {
                try {
                    text = Dx12Backend.getNgxStatus();
                } catch (Throwable t) {
                    text = "";
                }
            }
            this.ngxStatus = text == null ? "" : text;
        }
        return this.ngxStatus;
    }

    boolean showsNgxStatusLine(String search, Category category) {
        return search.isEmpty() && category == Category.UPSCALING
            && !this.ngxStatusLine().isEmpty();
    }

    /** 原生侧 XeSS 状态文案（只在首次进入页面时问一次 native，随后缓存）。 */
    String xessStatusLine() {
        if (this.xessStatus == null) {
            String text = "";
            if (Dx12Native.isLoaded()) {
                try {
                    text = Dx12Backend.getXessStatus();
                } catch (Throwable t) {
                    text = "";
                }
            }
            this.xessStatus = text == null ? "" : text;
        }
        return this.xessStatus;
    }

    boolean showsXessStatusLine(String search, Category category) {
        return search.isEmpty() && category == Category.UPSCALING
            && !this.xessStatusLine().isEmpty();
    }

    /** 选项列表的绘制起点（绘制与命中共用）。 */
    int rowsTop(VideoSettingsLayout lay, Options options, String search, Category category) {
        int top = lay.contentY + VideoSettingsLayout.HEADER_HEIGHT;
        if (options.isRestartRequiredToApplyVideoSettings()) {
            top += 14;
        }
        if (this.showsNgxStatusLine(search, category)) {
            top += 14;
        }
        if (this.showsXessStatusLine(search, category)) {
            top += 14;
        }
        if (this.showsReflexStatusLine(search, category)) {
            top += 14;
        }
        return top;
    }

    static List<Row> shownRows(List<Row> allRows, String search, Category category) {
        if (search.isBlank()) {
            return allRows.stream().filter(row -> row.category == category).toList();
        }
        String query = search.toLowerCase(Locale.ROOT);
        return allRows.stream()
            .filter(row -> row.label.toLowerCase(Locale.ROOT).contains(query))
            .toList();
    }

    static Row rowAt(List<Row> shown, VideoSettingsLayout lay, int rowTop, int scroll,
                     double mouseX, double mouseY) {
        int rowX = lay.contentX + 12;
        int rowW = lay.contentW - 24;
        if (mouseX < rowX || mouseX >= rowX + rowW
            || mouseY < rowTop || mouseY >= lay.listBottom) {
            return null;
        }
        for (int i = 0; i < shown.size(); i++) {
            int y = rowTop + i * VideoSettingsLayout.ROW_PITCH - scroll;
            if (mouseY >= y && mouseY < y + VideoSettingsLayout.ROW_HEIGHT) {
                return shown.get(i);
            }
        }
        return null;
    }

    static void playClick(Minecraft minecraft) {
        minecraft.getSoundManager().play(
            net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
                net.minecraft.sounds.SoundEvents.UI_BUTTON_CLICK, 1.0F));
    }

    static boolean handleRowClick(Row row, double mx, VideoSettingsLayout lay, Font font,
                                  Minecraft minecraft, java.util.function.Consumer<Row> setDragging) {
        if (row == null || !row.enabled()) {
            return true;
        }
        switch (row.kind) {
            case BOOLEAN -> {
                row.setValue(!(Boolean) row.option.get());
                playClick(minecraft);
            }
            case CYCLE -> {
                row.cycle(!minecraft.hasShiftDown());
                playClick(minecraft);
            }
            case SLIDER -> {
                int sliderX = row.sliderX(lay, font);
                if (mx >= sliderX && mx < sliderX + VideoSettingsLayout.SLIDER_WIDTH) {
                    setDragging.accept(row);
                    row.setValueFromMouse(lay, font, mx);
                }
            }
            default -> {
            }
        }
        return true;
    }

    static int clampScroll(int scroll, int maxScroll, double scrollY) {
        return Mth.clamp(
            scroll - (int) Math.signum(scrollY) * VideoSettingsLayout.ROW_PITCH,
            0, maxScroll);
    }

    static Category navCategoryAt(VideoSettingsLayout lay, double mx, double my) {
        int navItemX = lay.navX + 10;
        int navItemW = lay.navW - 20;
        if (mx < navItemX || mx >= navItemX + navItemW) {
            return null;
        }
        int navItemY = lay.navItemTop();
        for (Category cat : Category.values()) {
            if (my >= navItemY && my < navItemY + VideoSettingsLayout.NAV_ITEM_HEIGHT) {
                return cat;
            }
            navItemY += VideoSettingsLayout.NAV_ITEM_HEIGHT + VideoSettingsLayout.NAV_ITEM_GAP;
        }
        return null;
    }

    static boolean isPrimaryClick(MouseButtonEvent event) {
        return event.button() == 0;
    }
}
