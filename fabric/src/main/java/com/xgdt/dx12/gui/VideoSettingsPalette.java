package com.xgdt.dx12.gui;

/**
 * 玻璃配色快照：每帧从 {@link Dx12GlassUi} 同步（支持运行时切换主题与强调色）。
 */
final class VideoSettingsPalette {
    int text;
    int textDim;
    int textMuted;
    int accent;
    int rowBg;
    int rowBgHover;
    int panelTop;
    int panelBottom;
    int navTop;
    int navBottom;
    int shadow;
    int fieldBg;
    int fieldBgFocus;

    void refresh() {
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
        this.fieldBg = Dx12GlassUi.fieldBg();
        this.fieldBgFocus = Dx12GlassUi.fieldBgFocus();
    }
}
