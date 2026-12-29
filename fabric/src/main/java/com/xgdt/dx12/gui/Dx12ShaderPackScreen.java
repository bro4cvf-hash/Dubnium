package com.xgdt.dx12.gui;

import com.xgdt.dx12.dx12.Dx12ShaderPackRenderer;
import com.xgdt.dx12.shaderpack.ShaderPack;
import com.xgdt.dx12.shaderpack.ShaderPackManager;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import com.mojang.blaze3d.Blaze3D;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.util.Mth;

/**
 * 光影包设置界面：左侧光影包列表，右侧选中包的设置项，
 * 底部启用开关 / 重载 / 打开文件夹 / 完成。
 *
 * <p>外观与视频设置界面共用 {@link Dx12GlassUi}：1787x895 居中玻璃面板、
 * 大圆角抗锯齿、深色 / 浅色主题与可切换强调色。
 *
 * <p>光影包是 {@code .zip}（也支持已解压目录），放在 {@code <game_dir>/shaderpacks/}。
 */
public class Dx12ShaderPackScreen extends Screen {
    private final Screen parent;
    private final ShaderPackManager manager = ShaderPackManager.getInstance();
    private final ShaderPackLayout layout = new ShaderPackLayout();
    private final ShaderPackRenderer renderer = new ShaderPackRenderer();

    private List<ShaderPackManager.PackEntry> packs = List.of();
    private List<ShaderPack.Setting> settings = List.of();
    private int draggingSetting = -1;

    public Dx12ShaderPackScreen(Screen parent) {
        super(Component.literal("Shader Packs"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        try {
            Files.createDirectories(this.manager.directory());
        } catch (Exception ignored) {
            // 目录创建失败时列表为空，界面仍可打开。
        }
        this.refresh();
    }

    private void refresh() {
        this.packs = this.manager.list();
        this.settings = this.manager.currentSettings();
        this.layout.packScroll = 0;
        this.layout.settingScroll = 0;
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                                  float a) {
        super.extractBackground(graphics, mouseX, mouseY, a);
        // 父类在 menuBackgroundBlurriness >= 1 时已经模糊过一次（一帧只能模糊一次），
        // 因此只有在它没有模糊时才补一次，保证背景一定是高斯模糊的。
        if (this.minecraft.options.getMenuBackgroundBlurriness() < 1) {
            graphics.nextStratum();
            graphics.blurBeforeThisStratum();
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                                   float a) {
        boolean chinese = this.isChinese();
        this.renderer.refreshPalette();
        this.layout.compute(this.width, this.height, this.font, this.manager,
            this.packs, this.settings, chinese);

        // 两块玻璃面板：柔和投影 + 半透明渐变遮罩（不再是纯色）。
        this.renderer.drawPanels(graphics, this.layout);
        this.renderer.drawTopButtons(graphics, this.layout, mouseX, mouseY);
        this.renderer.drawPacks(graphics, this.font, this.layout, this.manager,
            this.packs, mouseX, mouseY, chinese);
        this.renderer.drawSettings(graphics, this.font, this.layout, this.manager,
            this.settings, mouseX, mouseY, chinese);
        this.renderer.drawFooter(graphics, this.font, this.layout, this.manager,
            mouseX, mouseY, chinese);
    }

    // ------------------------------------------------------------------
    // 交互
    // ------------------------------------------------------------------

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mx = event.x();
        double my = event.y();
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return super.mouseClicked(event, doubleClick);
        }
        ShaderPackLayout lay = this.layout;
        int closeSize = ShaderPackLayout.CLOSE_SIZE;
        if (ShaderPackLayout.isInside(mx, my, lay.themeX, lay.closeY, closeSize, closeSize)) {
            Dx12GlassUi.toggleTheme();
            this.playClick();
            return true;
        }
        if (ShaderPackLayout.isInside(mx, my, lay.accentX, lay.closeY, closeSize, closeSize)) {
            Dx12GlassUi.cycleAccent();
            this.playClick();
            return true;
        }
        if (ShaderPackLayout.isInside(mx, my, lay.closeX, lay.closeY, closeSize, closeSize)) {
            this.onClose();
            return true;
        }
        if (ShaderPackLayout.isInside(mx, my, lay.doneX, lay.doneY, lay.doneW, lay.doneH)) {
            this.onClose();
            return true;
        }
        if (ShaderPackLayout.isInside(mx, my, lay.enabledX, lay.enabledY, lay.enabledW, lay.enabledH)) {
            boolean enabled = !this.manager.isEnabled();
            if (enabled && this.manager.activeId().isEmpty() && !this.packs.isEmpty()) {
                ShaderPackManager.PackEntry first = this.packs.get(0);
                if (first.valid()) {
                    this.manager.select(first.id());
                }
            }
            this.manager.setEnabled(enabled);
            Dx12ShaderPackRenderer.getInstance().invalidate();
            this.settings = this.manager.currentSettings();
            this.playClick();
            return true;
        }
        if (ShaderPackLayout.isInside(mx, my, lay.reloadX, lay.reloadY, lay.reloadW, lay.reloadH)) {
            this.manager.reload();
            Dx12ShaderPackRenderer.getInstance().invalidate();
            this.refresh();
            this.playClick();
            return true;
        }
        if (ShaderPackLayout.isInside(mx, my, lay.folderX, lay.folderY, lay.folderW, lay.folderH)) {
            try {
                Files.createDirectories(this.manager.directory());
            } catch (Exception ignored) {
            }
            Blaze3D.openPath(this.manager.directory());
            return true;
        }

        // 左侧光影包列表
        if (ShaderPackLayout.isInside(mx, my, lay.listX, lay.packTop, lay.listW,
            lay.packBottom - lay.packTop)) {
            int index = (int) ((my - lay.packTop + lay.packScroll) / ShaderPackLayout.PACK_PITCH);
            if (index == 0) {
                this.manager.clearSelection();
                Dx12ShaderPackRenderer.getInstance().invalidate();
                this.settings = List.of();
                this.playClick();
                return true;
            }
            int packIndex = index - 1;
            if (packIndex >= 0 && packIndex < this.packs.size()) {
                ShaderPackManager.PackEntry entry = this.packs.get(packIndex);
                if (entry.valid()) {
                    this.manager.select(entry.id());
                    this.manager.setEnabled(true);
                    Dx12ShaderPackRenderer.getInstance().invalidate();
                    this.settings = this.manager.currentSettings();
                    lay.settingScroll = 0;
                    this.playClick();
                }
            }
            return true;
        }

        // 右侧设置项
        int settingIndex = this.settingAt(mx, my);
        if (settingIndex >= 0) {
            ShaderPack.Setting setting = this.settings.get(settingIndex);
            if (setting.isBoolean()) {
                float next = setting.numericValue() != 0.0f ? 0.0f : 1.0f;
                this.manager.setSetting(this.manager.activeId(), setting.name(), next);
                this.settings = this.manager.currentSettings();
                this.playClick();
            } else {
                this.draggingSetting = settingIndex;
                this.applySlider(setting, mx);
            }
            return true;
        }
        return true;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (this.draggingSetting >= 0 && event.button() == InputConstants.MOUSE_BUTTON_LEFT
            && this.draggingSetting < this.settings.size()) {
            this.applySlider(this.settings.get(this.draggingSetting), event.x());
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (this.draggingSetting >= 0) {
            this.draggingSetting = -1;
            this.settings = this.manager.currentSettings();
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
        ShaderPackLayout lay = this.layout;
        int delta = (int) Math.signum(scrollY);
        if (ShaderPackLayout.isInside(x, y, lay.listX, lay.packTop, lay.listW,
            lay.packBottom - lay.packTop)) {
            lay.packScroll = Mth.clamp(lay.packScroll - delta * ShaderPackLayout.PACK_PITCH,
                0, lay.packMaxScroll);
            return true;
        }
        int settingsTop = lay.settingsTop(this.font, this.manager);
        if (ShaderPackLayout.isInside(x, y, lay.settingsX, settingsTop, lay.settingsW,
            lay.settingsBottom() - settingsTop)) {
            lay.settingScroll = Mth.clamp(
                lay.settingScroll - delta * ShaderPackLayout.SETTING_PITCH,
                0, lay.settingMaxScroll);
            return true;
        }
        return super.mouseScrolled(x, y, scrollX, scrollY);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (event.isEscape()) {
            this.onClose();
            return true;
        }
        return super.keyPressed(event);
    }

    private int settingAt(double mouseX, double mouseY) {
        ShaderPackLayout lay = this.layout;
        int listTop = lay.settingsTop(this.font, this.manager);
        int listBottom = lay.settingsBottom();
        if (mouseX < lay.settingsX || mouseX >= lay.settingsX + lay.settingsW
            || mouseY < listTop || mouseY >= listBottom) {
            return -1;
        }
        int index = (int) ((mouseY - listTop + lay.settingScroll) / ShaderPackLayout.SETTING_PITCH);
        return index >= 0 && index < this.settings.size() ? index : -1;
    }

    private void applySlider(ShaderPack.Setting setting, double mouseX) {
        int controlRight = this.layout.settingsX + this.layout.settingsW - 12
            - ShaderPackLayout.CONTROL_RIGHT_PADDING;
        int valueW = this.font.width(ShaderPackLayout.formatNumber(setting.numericValue()));
        int sliderX = controlRight - valueW - ShaderPackLayout.VALUE_GAP
            - ShaderPackLayout.SLIDER_WIDTH;
        double fraction = Mth.clamp(
            (mouseX - sliderX) / (double) ShaderPackLayout.SLIDER_WIDTH, 0.0, 1.0);
        float value = (float) (setting.min() + fraction * (setting.max() - setting.min()));
        this.manager.setSetting(this.manager.activeId(), setting.name(), value);
        this.settings = this.manager.currentSettings();
    }

    private void playClick() {
        this.minecraft.getSoundManager().play(
            net.minecraft.client.resources.sounds.SimpleSoundInstance.forUI(
                net.minecraft.sounds.SoundEvents.UI_BUTTON_CLICK, 1.0F));
    }

    private boolean isChinese() {
        String code = this.minecraft.getLanguageManager().getSelected();
        return code != null && code.toLowerCase(Locale.ROOT).startsWith("zh");
    }

    @Override
    public void onClose() {
        this.minecraft.setScreenAndShow(this.parent);
    }
}
