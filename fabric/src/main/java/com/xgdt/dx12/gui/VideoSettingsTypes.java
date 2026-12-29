package com.xgdt.dx12.gui;

import com.xgdt.dx12.entity.EntityDistanceHelper;
import com.xgdt.dx12.mixin.OptionInstanceAccessor;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/**
 * Core data model for video settings: widget kinds, grouped sidebar categories
 * with icons, list items (section headers + rows), and dependency enable logic.
 */
final class VideoSettingsTypes {
    private VideoSettingsTypes() {
    }

    enum Kind {
        BOOLEAN, CYCLE, SLIDER, READONLY
    }

    /** Scrollable list entry: either an inline section header or a setting row. */
    record ListItem(String section, Row row, int y, int height) {
        boolean isSection() {
            return this.row == null;
        }
    }

    enum Category {
        DISPLAY("options.video.display.header", "显示", "Display", "显示", "Display", GlassUiAtlas.Icon.MONITOR, 0),
        QUALITY("options.video.quality.header", "质量", "Quality", "质量", "Quality", GlassUiAtlas.Icon.SLIDERS, 0),
        UPSCALING(null, "图形增强", "Graphics Enhancements", "增强", "Upscaling", GlassUiAtlas.Icon.SPARKLES, 0),
        OPTIMIZATIONS("options.gl4dx12.category.optimizations", "优化", "Optimizations", "优化", "Optimize", GlassUiAtlas.Icon.ZAP, 0),
        TRASH_PC("options.gl4dx12.category.trash_pc", "低配模式", "Trash PC", "低配", "Trash PC", GlassUiAtlas.Icon.CHIP, 0),
        ANIMATIONS("options.gl4dx12.category.animations", "动画", "Animations", "动画", "Animations", GlassUiAtlas.Icon.WAVE, 1),
        PARTICLES("options.gl4dx12.category.particles", "粒子", "Particles", "粒子", "Particles", GlassUiAtlas.Icon.DOTS, 1),
        DETAILS("options.gl4dx12.category.details", "细节", "Details", "细节", "Details", GlassUiAtlas.Icon.LAYERS, 1),
        PREFERENCES("options.video.preferences.header", "偏好", "Preferences", "偏好", "Prefs", GlassUiAtlas.Icon.GEAR, 1),
        SHADERS(null, "光影", "Shaders", "光影", "Shaders", GlassUiAtlas.Icon.PRISM, 2),
        DX_SUPPORT(null, "DX 支持", "DX Support", "DX 支持", "DX Support", GlassUiAtlas.Icon.CHIP, 2);

        private final String translationKey;
        private final String chineseLabel;
        private final String englishLabel;
        private final String shortZh;
        private final String shortEn;
        private final GlassUiAtlas.Icon icon;
        private final int group;

        Category(String translationKey, String chineseLabel, String englishLabel,
                 String shortZh, String shortEn, GlassUiAtlas.Icon icon, int group) {
            this.translationKey = translationKey;
            this.chineseLabel = chineseLabel;
            this.englishLabel = englishLabel;
            this.shortZh = shortZh;
            this.shortEn = shortEn;
            this.icon = icon;
            this.group = group;
        }

        Component label(boolean chinese) {
            if (this.translationKey == null) {
                return Component.literal(chinese ? this.chineseLabel : this.englishLabel);
            }
            return Component.translatable(this.translationKey);
        }

        String shortLabel(boolean chinese) {
            return chinese ? this.shortZh : this.shortEn;
        }

        GlassUiAtlas.Icon icon() {
            return this.icon;
        }

        int group() {
            return this.group;
        }
    }

    static final class Row {
        final OptionInstance<?> option;
        final Category category;
        final String section;
        final Kind kind;
        final String label;
        final String tooltipKey;
        final Dx12GlassUi.ImpactLevel impact;

        private final Options options;
        private final VideoSettingsOptions modOpts;
        private Object initialValue;
        private Object stagedValue;
        private Function<OptionInstance<?>, Object> valueLookup = OptionInstance::get;

        Row(OptionInstance<?> option, Category category, String section,
            Options options, VideoSettingsOptions modOpts) {
            this(option, category, section, null, null, options, modOpts);
        }

        Row(OptionInstance<?> option, Category category, String section, String tooltipKey,
            Dx12GlassUi.ImpactLevel impact, Options options, VideoSettingsOptions modOpts) {
            this.option = option;
            this.category = category;
            this.section = section;
            this.options = options;
            this.modOpts = modOpts;
            this.kind = this.classify();
            this.label = option.toString();
            this.tooltipKey = tooltipKey;
            this.impact = impact;
            this.syncFromOption();
        }

        void setValueLookup(Function<OptionInstance<?>, Object> lookup) {
            this.valueLookup = lookup != null ? lookup : OptionInstance::get;
        }

        Object currentValue() {
            return this.stagedValue;
        }

        boolean isChanged() {
            return !Objects.equals(this.stagedValue, this.initialValue);
        }

        void resetToInitial() {
            this.stagedValue = this.initialValue;
        }

        void syncFromOption() {
            Object live = this.option.get();
            this.initialValue = live;
            this.stagedValue = live;
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        void commit() {
            if (this.isChanged()) {
                ((OptionInstance) this.option).set(this.stagedValue);
            }
        }

        private Object val(OptionInstance<?> opt) {
            return this.valueLookup.apply(opt);
        }

        private int intVal(OptionInstance<Integer> opt) {
            Object v = this.val(opt);
            return v instanceof Integer i ? i : 0;
        }

        private boolean boolVal(OptionInstance<Boolean> opt) {
            return Boolean.TRUE.equals(this.val(opt));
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
                return this.val(this.options.textureFiltering())
                    == TextureFilteringMethod.ANISOTROPIC;
            }
            if (this.option == m.renderScaleOption) {
                if (this.intVal(m.xessSrOption) == 1) {
                    return false;
                }
                return this.intVal(m.dlssSrOption) != 1 || this.intVal(m.dlssQualityOption) == 5;
            }
            if (this.option == m.upscaleModeOption) {
                return this.intVal(m.dlssSrOption) != 1 && this.intVal(m.xessSrOption) != 1;
            }
            if (this.option == m.upscaleSharpnessOption) {
                return this.intVal(m.dlssSrOption) != 1 && this.intVal(m.xessSrOption) != 1
                    && (this.intVal(m.upscaleModeOption) == 1 || this.intVal(m.upscaleModeOption) == 2);
            }
            if (this.option == m.dlssQualityOption || this.option == m.dlssPresetOption) {
                return this.intVal(m.dlssSrOption) == 1;
            }
            if (this.option == m.xessQualityOption) {
                return this.intVal(m.xessSrOption) == 1;
            }
            if (this.option == m.dlssFgFramesOption) {
                return this.intVal(m.dlssFgOption) == 1;
            }
            if (this.option == m.dlssFgOption) {
                return this.intVal(m.xessSrOption) != 1;
            }
            if (this.option == m.frameGenOption) {
                return this.intVal(m.dlssFgOption) != 1;
            }
            if (this.option == m.frameGenFramesOption || this.option == m.frameGenStrengthOption) {
                return this.intVal(m.frameGenOption) == 1 && this.intVal(m.dlssFgOption) != 1;
            }
            if (this.option == m.lodDistanceOption || this.option == m.lodQualityOption) {
                return this.intVal(m.lodEnabledOption) == 1;
            }
            if (this.option == m.reflexBackendOption || this.option == m.reflexOffsetOption) {
                return this.intVal(m.reflexModeOption) != 0;
            }
            if (this.option == m.animWaterStillOption || this.option == m.animWaterFlowOption
                || this.option == m.animLavaStillOption || this.option == m.animLavaFlowOption
                || this.option == m.animFireOption || this.option == m.animPortalOption
                || this.option == m.animSculkOption) {
                return this.boolVal(m.animBlocksMasterOption);
            }
            if (this.option == m.particleBlockBreakOption
                || this.option == m.particleBlockBreakingOption
                || this.option == m.particleRainSplashOption) {
                return this.boolVal(m.particlesMasterOption);
            }
            if (this.option == m.fogOverworldOption || this.option == m.fogNetherOption
                || this.option == m.fogEndOption || this.option == m.fogWaterOption
                || this.option == m.fogLavaOption || this.option == m.fogPowderSnowOption) {
                return this.boolVal(m.fogMasterOption);
            }
            if (this.option == m.beaconBeamMaxHeightOption) {
                return this.boolVal(m.renderBeaconBeamOption);
            }
            return true;
        }

        @SuppressWarnings("unchecked")
        Component valueText() {
            Object current = this.stagedValue;
            if (this.option == this.options.entityDistanceScaling() && current instanceof Double scaling) {
                int chunks = this.options.getEffectiveRenderDistance();
                return Component.literal(EntityDistanceHelper.formatOptionValue(scaling, chunks));
            }
            Function<Object, Component> fmt =
                ((OptionInstanceAccessor<Object>) (Object) this.option).dx12$toString();
            String message = fmt.apply(current).getString();
            return Component.literal(VideoSettingsLayout.stripCaption(message, this.label));
        }

        int sliderX(VideoSettingsLayout lay) {
            int controlRight = lay.listRight - VideoSettingsLayout.ROW_PAD_X;
            return controlRight - VideoSettingsLayout.SLIDER_W;
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        double sliderFraction() {
            OptionInstance.SliderableValueSet values =
                (OptionInstance.SliderableValueSet) this.option.values();
            return values.toSliderValue(this.stagedValue);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        void setValueFromMouse(VideoSettingsLayout lay, double mouseX) {
            double fraction = Mth.clamp(
                (mouseX - this.sliderX(lay)) / (double) VideoSettingsLayout.SLIDER_W,
                0.0, 1.0);
            OptionInstance.SliderableValueSet values =
                (OptionInstance.SliderableValueSet) this.option.values();
            this.setStagedValue(values.fromSliderValue(fraction));
        }

        void setStagedValue(Object value) {
            this.stagedValue = value;
        }

        void cycle(boolean backwards) {
            Object current = this.stagedValue;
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
                this.setStagedValue(list.get(next));
                return;
            }
            if (values instanceof OptionInstance.SliderableValueSet) {
                @SuppressWarnings("rawtypes")
                OptionInstance.SliderableValueSet sliderable =
                    (OptionInstance.SliderableValueSet) values;
                Optional<?> next = backwards ? sliderable.previous(current)
                    : sliderable.next(current);
                next.ifPresent(this::setStagedValue);
            }
        }
    }
}
