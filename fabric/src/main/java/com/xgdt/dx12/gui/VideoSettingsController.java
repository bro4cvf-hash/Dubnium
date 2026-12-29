package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.InputConstants;
import com.xgdt.dx12.dx12.Dx12Backend;
import com.xgdt.dx12.dx12.Dx12Native;
import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
import com.xgdt.dx12.gui.VideoSettingsTypes.ListItem;
import com.xgdt.dx12.gui.VideoSettingsTypes.Row;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.Font;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;

/**
 * Native status caching (NGX / XeSS / Reflex), section-grouped list building,
 * hit-testing, and mouse dispatch for {@link Dx12VideoSettingsScreen}.
 */
final class VideoSettingsController {
    private String ngxStatus;
    private String xessStatus;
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

    int statusBannerHeight(Options options, String search, Category category) {
        int h = 0;
        if (options.isRestartRequiredToApplyVideoSettings()) {
            h += 18;
        }
        if (this.showsNgxStatusLine(search, category)) {
            h += 14;
        }
        if (this.showsXessStatusLine(search, category)) {
            h += 14;
        }
        if (this.showsReflexStatusLine(search, category)) {
            h += 14;
        }
        return h;
    }

    int rowsTop(VideoSettingsLayout lay, Options options, String search, Category category) {
        return lay.headerBottom + 5 + this.statusBannerHeight(options, search, category);
    }

    static List<Row> shownRows(List<Row> allRows, String search, Category category) {
        if (search.isBlank()) {
            return allRows.stream().filter(row -> row.category == category).toList();
        }
        String query = search.toLowerCase(Locale.ROOT);
        return allRows.stream()
            .filter(row -> row.label.toLowerCase(Locale.ROOT).contains(query)
                || (row.section != null && row.section.toLowerCase(Locale.ROOT).contains(query)))
            .toList();
    }

    static List<ListItem> buildListItems(List<Row> shown, boolean showSections) {
        List<ListItem> items = new ArrayList<>(shown.size() + 6);
        int y = 0;
        String lastSection = null;
        for (Row row : shown) {
            if (showSections && row.section != null && !row.section.equals(lastSection)) {
                if (lastSection != null) {
                    y += 4;
                }
                items.add(new ListItem(row.section, null, y, VideoSettingsLayout.SECTION_HEIGHT));
                y += VideoSettingsLayout.SECTION_HEIGHT;
                lastSection = row.section;
            }
            items.add(new ListItem(null, row, y, VideoSettingsLayout.ROW_HEIGHT));
            y += VideoSettingsLayout.ROW_PITCH;
        }
        return items;
    }

    static int totalListHeight(List<ListItem> items) {
        if (items.isEmpty()) {
            return 0;
        }
        ListItem last = items.get(items.size() - 1);
        return last.y() + last.height() + 4;
    }

    static Row rowAt(List<ListItem> items, VideoSettingsLayout lay, int rowTop, int scroll,
                     double mouseX, double mouseY) {
        if (mouseX < lay.listLeft || mouseX >= lay.listRight
            || mouseY < rowTop || mouseY >= lay.listBottom) {
            return null;
        }
        double relY = mouseY - rowTop + scroll;
        for (ListItem item : items) {
            if (!item.isSection() && relY >= item.y() && relY < item.y() + item.height()) {
                return item.row();
            }
        }
        return null;
    }

    static void playClick(Minecraft minecraft) {
        minecraft.getSoundManager().play(
            SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
    }

    static boolean handleRowClick(Row row, double mx, int button, VideoSettingsLayout lay,
                                  Font font, Minecraft minecraft, Consumer<Row> setDragging) {
        if (row == null || !row.enabled()) {
            return true;
        }
        switch (row.kind) {
            case BOOLEAN -> {
                if (button == InputConstants.MOUSE_BUTTON_LEFT) {
                    row.setValue(!(Boolean) row.option.get());
                    playClick(minecraft);
                }
            }
            case CYCLE -> {
                boolean backwards = button == InputConstants.MOUSE_BUTTON_RIGHT || minecraft.hasShiftDown();
                row.cycle(backwards);
                playClick(minecraft);
            }
            case SLIDER -> {
                if (button == InputConstants.MOUSE_BUTTON_LEFT) {
                    int sliderX = row.sliderX(lay, font);
                    int sliderEnd = sliderX + VideoSettingsLayout.SLIDER_WIDTH;
                    if (mx >= sliderX - 6 && mx <= sliderEnd + 6) {
                        setDragging.accept(row);
                        row.setValueFromMouse(lay, font, mx);
                    }
                }
            }
            default -> {
            }
        }
        return true;
    }

    static int clampScroll(int scroll, int maxScroll, double scrollY) {
        return Mth.clamp(
            scroll - (int) Math.signum(scrollY) * (VideoSettingsLayout.ROW_PITCH * 2),
            0, maxScroll);
    }

    static Category navCategoryAt(VideoSettingsLayout lay, double mx, double my) {
        int itemX = lay.navX + 7;
        int itemW = lay.navW - 14;
        if (mx < itemX || mx >= itemX + itemW) {
            return null;
        }
        for (Category cat : Category.values()) {
            int y = lay.navItemY(cat);
            if (my >= y && my < y + VideoSettingsLayout.NAV_ITEM_HEIGHT) {
                return cat;
            }
        }
        return null;
    }

    static boolean isPrimaryClick(MouseButtonEvent event) {
        return event.button() == InputConstants.MOUSE_BUTTON_LEFT;
    }
}
