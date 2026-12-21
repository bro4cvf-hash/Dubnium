package com.xgdt.dx12.gui;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * 视频设置界面的核心数据结构：控件类型、分类枚举与行模型（含依赖禁用逻辑）。
 */
final class VideoSettingsTypes {
    private VideoSettingsTypes() {
    }

    enum Kind {
        BOOLEAN, CYCLE, SLIDER, READONLY
    }

    enum Category {
        DISPLAY("options.video.display.header", "显示", "Display"),
        QUALITY("options.video.quality.header", "质量", "Quality"),
        UPSCALING(null, "图形增强", "Graphics Enhancements"),
        OPTIMIZATIONS("options.gl4dx12.category.optimizations", "优化", "Optimizations"),
        ANIMATIONS("options.gl4dx12.category.animations", "动画", "Animations"),
        PARTICLES("options.gl4dx12.category.particles", "粒子", "Particles"),
        DETAILS("options.gl4dx12.category.details", "细节", "Details"),
        PREFERENCES("options.video.preferences.header", "偏好", "Preferences"),
        SHADERS(null, "光影", "Shaders"),
        DX_SUPPORT(null, "DX 支持", "DX Support");

        private final String translationKey;
        private final String chineseLabel;
        private final String englishLabel;

        Category(String translationKey, String chineseLabel, String englishLabel) {
            this.translationKey = translationKey;
            this.chineseLabel = chineseLabel;
            this.englishLabel = englishLabel;
        }

        Component label(boolean chinese) {
            if (this.translationKey == null) {
                return Component.literal(chinese ? this.chineseLabel : this.englishLabel);
            }
            return Component.translatable(this.translationKey);
        }
    }

    static final class Row {
        final OptionInstance<?> option;
        final Category category;
        final Kind kind;
        final String label;
        final String tooltipKey;
        final Dx12GlassUi.ImpactLevel impact;

        private final Options options;
        private final VideoSettingsOptions modOpts;
        private AbstractWidget probe;
        private Object probeValue;
        /** 悬停缓动（行底色）。 */
        final Dx12GlassUi.Anim hoverAnim = new Dx12GlassUi.Anim();
        /** 开关 knob 的位置缓动。 */
        final Dx12GlassUi.Anim switchAnim = new Dx12GlassUi.Anim();

        Row(OptionInstance<?> option, Category category, Options options,
            VideoSettingsOptions modOpts) {
            this(option, category, null, null, options, modOpts);
        }

        Row(OptionInstance<?> option, Category category, String tooltipKey,
            Dx12GlassUi.ImpactLevel impact, Options options, VideoSettingsOptions modOpts) {
            this.option = option;
            this.category = category;
            this.options = options;
            this.modOpts = modOpts;
            this.kind = this.classify();
            this.label = option.toString();
            this.tooltipKey = tooltipKey;
            this.impact = impact;
        }

        private Kind classify() {
            if (this.option == this.options.preferredGraphicsBackend()) {
                return Kind.READONLY;
            }
            if (this.option.get() instanceof Boolean) {
                return Kind.BOOLEAN;
            }
            OptionInstance.ValueSet<?> values = this.option.values();
            if (values instanceof OptionInstance.SliderableOrCyclableValueSet<?> set) {
                return set.createCycleButton() ? Kind.CYCLE : Kind.SLIDER;
            }
            if (values instanceof OptionInstance.CycleableValueSet<?>) {
                return Kind.CYCLE;
            }
            if (values instanceof OptionInstance.SliderableValueSet<?>) {
                return Kind.SLIDER;
            }
            return Kind.CYCLE;
        }

        boolean enabled() {
            if (this.kind == Kind.READONLY) {
                return false;
            }
            VideoSettingsOptions m = this.modOpts;
            if (this.option == this.options.maxAnisotropyBit()) {
                return this.options.textureFiltering().get()
                    == TextureFilteringMethod.ANISOTROPIC;
            }
            // 渲染缩放：DLSS 超分开启时由质量档位决定；仅 Custom 档可手动调。
            // XeSS 没有自定义档，开启时渲染缩放始终由质量档位决定。
            if (this.option == m.renderScaleOption) {
                if (m.xessSrOption.get() == 1) {
                    return false;
                }
                return m.dlssSrOption.get() != 1 || m.dlssQualityOption.get() == 5;
            }
            // DLSS / XeSS 超分开启时 blit 直接使用超分输出，双线性/CAS 不再参与。
            if (this.option == m.upscaleModeOption) {
                return m.dlssSrOption.get() != 1 && m.xessSrOption.get() != 1;
            }
            // 锐化强度仅在上采样模式为 CAS 时生效。
            if (this.option == m.upscaleSharpnessOption) {
                return m.dlssSrOption.get() != 1 && m.xessSrOption.get() != 1
                    && m.upscaleModeOption.get() == 1;
            }
            // 质量档 / 渲染预设只在 DLSS 超分开启时可调。
            if (this.option == m.dlssQualityOption || this.option == m.dlssPresetOption) {
                return m.dlssSrOption.get() == 1;
            }
            // XeSS 质量档只在 XeSS 超分开启时可调。
            if (this.option == m.xessQualityOption) {
                return m.xessSrOption.get() == 1;
            }
            // 生成帧数量只在 DLSS-G 开启时可调。
            if (this.option == m.dlssFgFramesOption) {
                return m.dlssFgOption.get() == 1;
            }
            // DLSS-G 需要 DLSS 超分，且与 XeSS 超分不能同时启用。
            if (this.option == m.dlssFgOption) {
                return m.xessSrOption.get() != 1;
            }
            // 自研插帧与 DLSS-G 互斥。
            if (this.option == m.frameGenOption) {
                return m.dlssFgOption.get() != 1;
            }
            // 自研插帧生成帧数与插值权重仅在自研插帧开启（且 DLSS-G 关闭）时生效。
            if (this.option == m.frameGenFramesOption || this.option == m.frameGenStrengthOption) {
                return m.frameGenOption.get() == 1 && m.dlssFgOption.get() != 1;
            }
            // LOD 距离与精度只在远视距 LOD 开启时可调。
            if (this.option == m.lodDistanceOption || this.option == m.lodQualityOption) {
                return m.lodEnabledOption.get() == 1;
            }
            if (this.option == m.reflexBackendOption || this.option == m.reflexOffsetOption) {
                return m.reflexModeOption.get() != 0;
            }
            // Wave 7C 依赖：子开关随总开关灰化。
            if (this.option == m.animWaterStillOption || this.option == m.animWaterFlowOption
                || this.option == m.animLavaStillOption || this.option == m.animLavaFlowOption
                || this.option == m.animFireOption || this.option == m.animPortalOption
                || this.option == m.animSculkOption) {
                return Boolean.TRUE.equals(m.animBlocksMasterOption.get());
            }
            if (this.option == m.particleBlockBreakOption
                || this.option == m.particleBlockBreakingOption
                || this.option == m.particleRainSplashOption) {
                return Boolean.TRUE.equals(m.particlesMasterOption.get());
            }
            if (this.option == m.fogOverworldOption || this.option == m.fogNetherOption
                || this.option == m.fogEndOption || this.option == m.fogWaterOption
                || this.option == m.fogLavaOption || this.option == m.fogPowderSnowOption) {
                return Boolean.TRUE.equals(m.fogMasterOption.get());
            }
            if (this.option == m.beaconBeamMaxHeightOption) {
                return Boolean.TRUE.equals(m.renderBeaconBeamOption.get());
            }
            return true;
        }

        /**
         * 借用原版控件生成"当前值"的本地化文本，再裁掉前缀的选项名，
         * 这样不需要自己维护每种选项的格式化逻辑。
         */
        Component valueText() {
            Object current = this.option.get();
            if (this.probe == null || !Objects.equals(this.probeValue, current)) {
                this.probe = this.option.createButton(this.options, 0, 0, 100);
                this.probeValue = current;
            }
            String message = this.probe.getMessage().getString();
            return Component.literal(VideoSettingsLayout.stripCaption(message, this.label));
        }

        int sliderX(VideoSettingsLayout lay, Font font) {
            int controlRight = lay.contentX + lay.contentW - 12
                - VideoSettingsLayout.CONTROL_RIGHT_PADDING;
            int valueW = font.width(this.valueText());
            return controlRight - valueW - VideoSettingsLayout.VALUE_GAP
                - VideoSettingsLayout.SLIDER_WIDTH;
        }

        @SuppressWarnings("rawtypes")
        double sliderFraction() {
            OptionInstance.SliderableValueSet values =
                (OptionInstance.SliderableValueSet) this.option.values();
            return values.toSliderValue(this.option.get());
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        void setValueFromMouse(VideoSettingsLayout lay, Font font, double mouseX) {
            double fraction = Mth.clamp(
                (mouseX - this.sliderX(lay, font)) / (double) VideoSettingsLayout.SLIDER_WIDTH,
                0.0, 1.0);
            OptionInstance.SliderableValueSet values =
                (OptionInstance.SliderableValueSet) this.option.values();
            this.setValue(values.fromSliderValue(fraction));
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        void setValue(Object value) {
            ((OptionInstance) this.option).set(value);
            this.probeValue = null;
        }

        void cycle(boolean backwards) {
            Object current = this.option.get();
            OptionInstance.ValueSet<?> values = this.option.values();
            if (values instanceof OptionInstance.CycleableValueSet<?> cycleable) {
                List<?> list = cycleable.valueListSupplier().getSelectedList();
                int index = list.indexOf(current);
                if (index < 0 || list.isEmpty()) {
                    return;
                }
                int next = backwards
                    ? (index - 1 + list.size()) % list.size()
                    : (index + 1) % list.size();
                this.setValue(list.get(next));
                return;
            }
            if (values instanceof OptionInstance.SliderableValueSet) {
                @SuppressWarnings("rawtypes")
                OptionInstance.SliderableValueSet sliderable =
                    (OptionInstance.SliderableValueSet) values;
                Optional<?> next = backwards ? sliderable.previous(current)
                    : sliderable.next(current);
                next.ifPresent(this::setValue);
            }
        }
    }
}
