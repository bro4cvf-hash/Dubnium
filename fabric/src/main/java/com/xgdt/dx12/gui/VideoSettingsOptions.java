package com.xgdt.dx12.gui;

import com.mojang.blaze3d.platform.Monitor;
import com.mojang.blaze3d.platform.VideoMode;
import com.mojang.blaze3d.platform.Window;
import com.mojang.serialization.Codec;
import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.dx12.Dx12Backend;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.network.chat.Component;

/**
 * 「图形增强」、Reflex、LOD、动画、粒子与雾效的自有 {@link OptionInstance} 状态。
 */
final class VideoSettingsOptions {
    OptionInstance<Integer> fullscreenResolution;

    // 「图形增强」页的自有选项：直接读写 Dx12Config，不进入原版 Options。
    OptionInstance<Integer> renderScaleOption;
    OptionInstance<Integer> upscaleModeOption;
    OptionInstance<Integer> upscaleSharpnessOption;
    OptionInstance<Integer> frameGenOption;
    OptionInstance<Integer> frameGenFramesOption;
    OptionInstance<Integer> frameGenStrengthOption;
    OptionInstance<Integer> dlssSrOption;
    OptionInstance<Integer> dlssQualityOption;
    OptionInstance<Integer> dlssPresetOption;
    OptionInstance<Integer> dlssFgOption;
    OptionInstance<Integer> dlssFgFramesOption;
    OptionInstance<Integer> xessSrOption;
    OptionInstance<Integer> xessQualityOption;
    OptionInstance<Integer> lodEnabledOption;
    OptionInstance<Integer> lodDistanceOption;
    OptionInstance<Integer> lodQualityOption;
    OptionInstance<Boolean> showFpsOption;
    OptionInstance<Boolean> cullLeavesCrossSpeciesOption;
    OptionInstance<Boolean> cullMangroveRootsOption;
    OptionInstance<Boolean> tuneVanillaThreadPrioritiesOption;
    OptionInstance<Boolean> staticBeCacheOption;
    OptionInstance<Integer> reflexModeOption;
    OptionInstance<Integer> reflexBackendOption;
    OptionInstance<Integer> reflexOffsetOption;

    // Wave 7C: 依赖关系需要引用实例的父/子开关（其余项直接通过 helper 注册）。
    OptionInstance<Boolean> animBlocksMasterOption;
    OptionInstance<Boolean> animWaterStillOption;
    OptionInstance<Boolean> animWaterFlowOption;
    OptionInstance<Boolean> animLavaStillOption;
    OptionInstance<Boolean> animLavaFlowOption;
    OptionInstance<Boolean> animFireOption;
    OptionInstance<Boolean> animPortalOption;
    OptionInstance<Boolean> animSculkOption;

    OptionInstance<Boolean> particlesMasterOption;
    OptionInstance<Boolean> particleBlockBreakOption;
    OptionInstance<Boolean> particleBlockBreakingOption;
    OptionInstance<Boolean> particleRainSplashOption;

    OptionInstance<Boolean> fogMasterOption;
    OptionInstance<Boolean> fogOverworldOption;
    OptionInstance<Boolean> fogNetherOption;
    OptionInstance<Boolean> fogEndOption;
    OptionInstance<Boolean> fogWaterOption;
    OptionInstance<Boolean> fogLavaOption;
    OptionInstance<Boolean> fogPowderSnowOption;

    OptionInstance<Boolean> renderBeaconBeamOption;
    OptionInstance<Integer> beaconBeamMaxHeightOption;

    /** 与原版一致的全屏分辨率选项（只存在于界面内，不写入 options 字段）。 */
    void buildFullscreenResolutionOption(Minecraft minecraft) {
        Window window = minecraft.getWindow();
        Monitor monitor = window.findBestMonitor();
        int initialValue;
        if (monitor == null) {
            initialValue = -1;
        } else {
            Optional<VideoMode> preferred = window.getPreferredFullscreenVideoMode();
            initialValue = preferred.map(monitor::indexOfMode).orElse(-1);
        }
        this.fullscreenResolution = new OptionInstance<>("options.fullscreen.resolution",
            OptionInstance.noTooltip(), (caption, value) -> {
                if (monitor == null) {
                    return Component.translatable("options.fullscreen.unavailable");
                }
                if (value == -1) {
                    return Options.genericValueLabel(caption,
                        Component.translatable("options.fullscreen.current"));
                }
                VideoMode mode = monitor.mode(value);
                return Options.genericValueLabel(caption,
                    Component.translatable("options.fullscreen.entry", mode.getWidth(),
                        mode.getHeight(), mode.getRefreshRate(),
                        mode.getRedBits() + mode.getGreenBits() + mode.getBlueBits()));
            }, new OptionInstance.IntRange(-1, monitor != null ? monitor.modeCount() - 1 : -1),
            initialValue, value -> {
                if (monitor == null) {
                    return;
                }
                window.setPreferredFullscreenVideoMode(value == -1
                    ? Optional.empty()
                    : Optional.of(monitor.mode(value)));
            });
    }

    /**
     * 「图形增强」页的选项：内部渲染缩放 + 上采样滤镜。
     *
     * <p>这三项保存在 mod 自己的配置文件里（{@link Dx12Config}），不参与原版
     * Options 的序列化；渲染缩放由 {@code GameRendererRenderScaleMixin} 生效，
     * 上采样由原生 blit 管线在放大到窗口时执行。
     */
    void buildUpscalingOptions(BooleanSupplier isChinese, Runnable onReflexChanged) {
        Dx12Config cfg = Dx12Config.getInstance();
        this.renderScaleOption = new OptionInstance<>(
            "options.gl4dx12.render_scale", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption, Component.literal(value + "%")),
            new OptionInstance.IntRange(50, 100), cfg.getRenderScale(), cfg::setRenderScale);
        this.upscaleModeOption = new OptionInstance<>(
            "options.gl4dx12.upscale_mode", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.upscaleModeLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1, 2), Codec.INT), cfg.getUpscaleMode(),
            value -> { cfg.setUpscaleMode(value); Dx12Backend.pushUpscaleParams(); });
        this.upscaleSharpnessOption = new OptionInstance<>(
            "options.gl4dx12.upscale_sharpness", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption, Component.literal(value + "%")),
            new OptionInstance.IntRange(0, 100), cfg.getUpscaleSharpness(),
            value -> { cfg.setUpscaleSharpness(value); Dx12Backend.pushUpscaleParams(); });
        this.frameGenOption = new OptionInstance<>(
            "options.gl4dx12.frame_gen", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.frameGenLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getFrameGen(),
            value -> { cfg.setFrameGen(value); Dx12Backend.pushFrameGenParams(); });
        this.frameGenFramesOption = new OptionInstance<>(
            "options.gl4dx12.frame_gen_frames", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.frameGenFramesLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(1, 2, 3, 4, 5), Codec.INT), cfg.getFrameGenFrames(),
            value -> { cfg.setFrameGenFrames(value); Dx12Backend.pushFrameGenParams(); });
        this.frameGenStrengthOption = new OptionInstance<>(
            "options.gl4dx12.frame_gen_strength", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption, Component.literal(value + "%")),
            new OptionInstance.IntRange(0, 100), cfg.getFrameGenStrength(),
            value -> { cfg.setFrameGenStrength(value); Dx12Backend.pushFrameGenParams(); });
        this.dlssSrOption = new OptionInstance<>(
            "options.gl4dx12.dlss_sr", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.dlssSrLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getDlssSr(),
            value -> { cfg.setDlssSr(value); Dx12Backend.pushDlssConfig(); });
        this.dlssQualityOption = new OptionInstance<>(
            "options.gl4dx12.dlss_quality", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.dlssQualityLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1, 2, 3, 4, 5), Codec.INT), cfg.getDlssQuality(),
            value -> { cfg.setDlssQuality(value); Dx12Backend.pushDlssConfig(); });
        this.dlssPresetOption = new OptionInstance<>(
            "options.gl4dx12.dlss_preset", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.dlssPresetLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 10, 11, 12, 13), Codec.INT), cfg.getDlssPreset(),
            value -> { cfg.setDlssPreset(value); Dx12Backend.pushDlssConfig(); });
        this.dlssFgOption = new OptionInstance<>(
            "options.gl4dx12.dlss_fg", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.dlssFgLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getDlssFg(),
            value -> { cfg.setDlssFg(value); Dx12Backend.pushDlssConfig(); });
        this.dlssFgFramesOption = new OptionInstance<>(
            "options.gl4dx12.dlss_fg_frames", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.dlssFgFramesLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(1, 2, 3, 4, 5), Codec.INT), cfg.getDlssFgFrames(),
            value -> { cfg.setDlssFgFrames(value); Dx12Backend.pushDlssConfig(); });
        this.xessSrOption = new OptionInstance<>(
            "options.gl4dx12.xess_sr", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.xessSrLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getXessSr(),
            value -> {
                cfg.setXessSr(value);
                if (value == 1) {
                    // DLSS 超分与 XeSS 超分互斥；DLSS-G 依赖 DLSS 超分，一并关闭。
                    cfg.setDlssSr(0);
                    this.dlssSrOption.set(0);
                    cfg.setDlssFg(0);
                    this.dlssFgOption.set(0);
                }
                Dx12Backend.pushXessConfig();
            });
        this.xessQualityOption = new OptionInstance<>(
            "options.gl4dx12.xess_quality", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.xessQualityLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1, 2, 3, 4), Codec.INT), cfg.getXessQuality(),
            value -> { cfg.setXessQuality(value); Dx12Backend.pushXessConfig(); });
        this.lodEnabledOption = new OptionInstance<>(
            "options.gl4dx12.lod_enabled", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.lodEnabledLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getLodEnabled(), cfg::setLodEnabled);
        this.lodDistanceOption = new OptionInstance<>(
            "options.gl4dx12.lod_distance", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.lodDistanceLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.IntRange(Dx12Config.LOD_DISTANCE_MIN, Dx12Config.LOD_DISTANCE_MAX),
            cfg.getLodDistance(), cfg::setLodDistance);
        this.lodQualityOption = new OptionInstance<>(
            "options.gl4dx12.lod_quality", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.lodQualityLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1, 2), Codec.INT), cfg.getLodQuality(), cfg::setLodQuality);
        this.showFpsOption = OptionInstance.createBoolean(
            "options.gl4dx12.show_fps", cfg.isShowFps(), cfg::setShowFps);
        this.cullLeavesCrossSpeciesOption = OptionInstance.createBoolean(
            "options.gl4dx12.cull_leaves_cross_species", cfg.isCullLeavesCrossSpecies(), value -> {
                cfg.setCullLeavesCrossSpecies(value);
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.levelExtractor != null) {
                    mc.levelExtractor.allChanged();
                }
            });
        this.cullMangroveRootsOption = OptionInstance.createBoolean(
            "options.gl4dx12.cull_mangrove_roots", cfg.isCullMangroveRoots(), value -> {
                cfg.setCullMangroveRoots(value);
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.levelExtractor != null) {
                    mc.levelExtractor.allChanged();
                }
            });
        this.tuneVanillaThreadPrioritiesOption = OptionInstance.createBoolean(
            "options.gl4dx12.tune_vanilla_thread_priorities", cfg.isTuneVanillaThreadPriorities(),
            cfg::setTuneVanillaThreadPriorities);
        this.staticBeCacheOption = OptionInstance.createBoolean(
            "options.gl4dx12.static_be_cache", cfg.isStaticBeCache(), cfg::setStaticBeCache);
        this.reflexModeOption = new OptionInstance<>(
            "options.gl4dx12.reflex_mode", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.reflexModeLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1, 2), Codec.INT), cfg.getReflexMode(),
            value -> { cfg.setReflexMode(value); Dx12Backend.pushReflexConfig(); onReflexChanged.run(); });
        this.reflexBackendOption = new OptionInstance<>(
            "options.gl4dx12.reflex_backend", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(VideoSettingsLabels.reflexBackendLabel(value, isChinese.getAsBoolean()))),
            new OptionInstance.Enum<>(List.of(0, 1), Codec.INT), cfg.getReflexBackend(),
            value -> { cfg.setReflexBackend(value); Dx12Backend.pushReflexConfig(); onReflexChanged.run(); });
        this.reflexOffsetOption = new OptionInstance<>(
            "options.gl4dx12.reflex_offset_us", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal((value > 0 ? "+" : "") + value + " us")),
            new OptionInstance.IntRange(-2000, 2000), cfg.getReflexOffsetUs(),
            value -> { cfg.setReflexOffsetUs(value); Dx12Backend.pushReflexConfig(); onReflexChanged.run(); });

        // ---- Wave 7C: Animations / Particles / Fog / Beacon dependencies ----
        this.animBlocksMasterOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.anim_blocks_master", cfg::isAnimBlocksMaster, cfg::setAnimBlocksMaster);
        this.animWaterStillOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.anim_water_still", cfg::isAnimWaterStill, cfg::setAnimWaterStill);
        this.animWaterFlowOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.anim_water_flow", cfg::isAnimWaterFlow, cfg::setAnimWaterFlow);
        this.animLavaStillOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.anim_lava_still", cfg::isAnimLavaStill, cfg::setAnimLavaStill);
        this.animLavaFlowOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.anim_lava_flow", cfg::isAnimLavaFlow, cfg::setAnimLavaFlow);
        this.animFireOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.anim_fire", cfg::isAnimFire, cfg::setAnimFire);
        this.animPortalOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.anim_portal", cfg::isAnimPortal, cfg::setAnimPortal);
        this.animSculkOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.anim_sculk", cfg::isAnimSculk, cfg::setAnimSculk);

        this.particlesMasterOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.particles_master", cfg::isParticlesMaster, cfg::setParticlesMaster);
        this.particleBlockBreakOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.particle_block_break", cfg::isParticleBlockBreak, cfg::setParticleBlockBreak);
        this.particleBlockBreakingOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.particle_block_breaking", cfg::isParticleBlockBreaking, cfg::setParticleBlockBreaking);
        this.particleRainSplashOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.particle_rain_splash", cfg::isParticleRainSplash, cfg::setParticleRainSplash);

        this.fogMasterOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.fog_master", cfg::isFogMaster, cfg::setFogMaster);
        this.fogOverworldOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.fog_overworld", cfg::isFogOverworld, cfg::setFogOverworld);
        this.fogNetherOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.fog_nether", cfg::isFogNether, cfg::setFogNether);
        this.fogEndOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.fog_end", cfg::isFogEnd, cfg::setFogEnd);
        this.fogWaterOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.fog_water", cfg::isFogWater, cfg::setFogWater);
        this.fogLavaOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.fog_lava", cfg::isFogLava, cfg::setFogLava);
        this.fogPowderSnowOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.fog_powder_snow", cfg::isFogPowderSnow, cfg::setFogPowderSnow);

        this.renderBeaconBeamOption = VideoSettingsLabels.boolOpt(
            "options.gl4dx12.render_beacon_beam", cfg::isRenderBeaconBeam, cfg::setRenderBeaconBeam);
        this.beaconBeamMaxHeightOption = new OptionInstance<>(
            "options.gl4dx12.beacon_beam_max_height", OptionInstance.noTooltip(),
            (caption, value) -> Options.genericValueLabel(caption,
                Component.literal(isChinese.getAsBoolean() ? value + " 格" : value + " blocks")),
            new OptionInstance.IntRange(32, 512), cfg.getBeaconBeamMaxHeight(),
            cfg::setBeaconBeamMaxHeight);
    }
}
