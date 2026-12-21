package com.xgdt.dx12.gui;

/**
 * Per-frame color token snapshot synced from {@link Dx12GlassUi}.
 */
final class VideoSettingsPalette {
    int text;
    int textDim;
    int textMuted;
    int accent;
    int onAccent;
    int border;
    int divider;
    int rowBg;
    int rowBgHover;
    int panelBg;
    int navBg;
    int shadow;
    int fieldBg;
    int fieldBgFocus;

    void refresh() {
        this.text = Dx12GlassUi.text();
        this.textDim = Dx12GlassUi.textDim();
        this.textMuted = Dx12GlassUi.textMuted();
        this.accent = Dx12GlassUi.accent();
        this.onAccent = Dx12GlassUi.onAccentText();
        this.border = Dx12GlassUi.border();
        this.divider = Dx12GlassUi.divider();
        this.rowBg = Dx12GlassUi.rowBg();
        this.rowBgHover = Dx12GlassUi.rowBgHover();
        this.panelBg = Dx12GlassUi.panelBg();
        this.navBg = Dx12GlassUi.navBg();
        this.shadow = Dx12GlassUi.shadow();
        this.fieldBg = Dx12GlassUi.fieldBg();
        this.fieldBgFocus = Dx12GlassUi.fieldBgFocus();
    }
}
