package com.xgdt.dx12.gui;

import com.xgdt.dx12.config.Dx12Config;
import com.xgdt.dx12.gui.VideoSettingsTypes.Category;
import com.xgdt.dx12.gui.VideoSettingsTypes.Row;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;

/**
 * 构建 {@link Dx12VideoSettingsScreen} 的全部设置行（按分类分组）。
 */
final class VideoSettingsRowBuilder {
    private VideoSettingsRowBuilder() {
    }

    static void buildRows(List<Row> allRows, Options options, VideoSettingsOptions modOpts) {
        allRows.clear();
        for (OptionInstance<?> option : displayOptions(options, modOpts)) {
            allRows.add(new Row(option, Category.DISPLAY, options, modOpts));
        }
        for (OptionInstance<?> option : qualityOptions(options, modOpts)) {
            allRows.add(new Row(option, Category.QUALITY, options, modOpts));
        }
        for (OptionInstance<?> option : upscalingOptions(modOpts)) {
            allRows.add(new Row(option, Category.UPSCALING, options, modOpts));
        }
        addOptimizationRows(allRows, options, modOpts);
        addAnimationRows(allRows, options, modOpts);
        addParticleRows(allRows, options, modOpts);
        addDetailRows(allRows, options, modOpts);
        for (OptionInstance<?> option : preferenceOptions(options, modOpts)) {
            allRows.add(new Row(option, Category.PREFERENCES, options, modOpts));
        }
    }

    private static void addRow(List<Row> allRows, Options options, VideoSettingsOptions modOpts,
                               Category cat, OptionInstance<?> option, String key,
                               Dx12GlassUi.ImpactLevel impact) {
        allRows.add(new Row(option, cat, key + ".tooltip", impact, options, modOpts));
    }

    private static void addOptBool(List<Row> allRows, Options options, VideoSettingsOptions modOpts,
                                   String key, Supplier<Boolean> getter, Consumer<Boolean> setter,
                                   Dx12GlassUi.ImpactLevel impact) {
        addRow(allRows, options, modOpts, Category.OPTIMIZATIONS,
            VideoSettingsLabels.boolOpt(key, getter, setter), key, impact);
    }

    private static void addDetailBool(List<Row> allRows, Options options, VideoSettingsOptions modOpts,
                                      String key, Supplier<Boolean> getter, Consumer<Boolean> setter,
                                      Dx12GlassUi.ImpactLevel impact) {
        addRow(allRows, options, modOpts, Category.DETAILS,
            VideoSettingsLabels.boolOpt(key, getter, setter), key, impact);
    }

    private static void addOptimizationRows(List<Row> allRows, Options options,
                                            VideoSettingsOptions modOpts) {
        Dx12Config cfg = Dx12Config.getInstance();
        Dx12GlassUi.ImpactLevel low = Dx12GlassUi.ImpactLevel.LOW;
        Dx12GlassUi.ImpactLevel med = Dx12GlassUi.ImpactLevel.MEDIUM;
        Dx12GlassUi.ImpactLevel high = Dx12GlassUi.ImpactLevel.HIGH;

        addOptBool(allRows, options, modOpts, "options.gl4dx12.terrain_rgss", cfg::isTerrainRgss, cfg::setTerrainRgss, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.terrain_fade_in", cfg::isTerrainFadeIn, cfg::setTerrainFadeIn, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.deferred_sky", cfg::isDeferredSky, cfg::setDeferredSky, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.nearest_plane_quad_sort", cfg::isNearestPlaneQuadSort, cfg::setNearestPlaneQuadSort, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.fancy_cloud_prepass", cfg::isFancyCloudPrepass, cfg::setFancyCloudPrepass, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.gui_item_glint_split", cfg::isGuiItemGlintSplit, cfg::setGuiItemGlintSplit, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.text_effect_merge", cfg::isTextEffectMerge, cfg::setTextEffectMerge, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.debug_chart_merge", cfg::isDebugChartMerge, cfg::setDebugChartMerge, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.font_anti_thrash", cfg::isFontAntiThrash, cfg::setFontAntiThrash, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.entity_renderer_cache", cfg::isEntityRendererCache, cfg::setEntityRendererCache, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.be_light_cache", cfg::isBeLightCache, cfg::setBeLightCache, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.entity_shadow_cache", cfg::isEntityShadowCache, cfg::setEntityShadowCache, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.cull_box_memo", cfg::isCullBoxMemo, cfg::setCullBoxMemo, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.entity_state_reuse", cfg::isEntityStateReuse, cfg::setEntityStateReuse, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.submit_pose_pool", cfg::isSubmitPosePool, cfg::setSubmitPosePool, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.idle_be_ticks", cfg::isIdleBeTicks, cfg::setIdleBeTicks, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.outline_scissor", cfg::isOutlineScissor, cfg::setOutlineScissor, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.sprite_mip_release", cfg::isSpriteMipRelease, cfg::setSpriteMipRelease, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.block_state_cache_batch", cfg::isBlockStateCacheBatch, cfg::setBlockStateCacheBatch, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.zip_pack_index", cfg::isZipPackIndex, cfg::setZipPackIndex, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.vector_interner", cfg::isVectorInterner, cfg::setVectorInterner, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.enclosed_fluid_cull", cfg::isEnclosedFluidCull, cfg::setEnclosedFluidCull, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.pane_cap_cull", cfg::isPaneCapCull, cfg::setPaneCapCull, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.full_cube_shape_canon", cfg::isFullCubeShapeCanon, cfg::setFullCubeShapeCanon, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.cube_model_shared_verts", cfg::isCubeModelSharedVerts, cfg::setCubeModelSharedVerts, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.weather_far_plane_cap", cfg::isWeatherFarPlaneCap, cfg::setWeatherFarPlaneCap, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.buffer_geometric_growth", cfg::isBufferGeometricGrowth, cfg::setBufferGeometricGrowth, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.opaque_batch_pipeline_sort", cfg::isOpaqueBatchPipelineSort, cfg::setOpaqueBatchPipelineSort, high);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.render_type_hash_lookup", cfg::isRenderTypeHashLookup, cfg::setRenderTypeHashLookup, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.particle_corner_cache", cfg::isParticleCornerCache, cfg::setParticleCornerCache, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.particle_light_cache", cfg::isParticleLightCache, cfg::setParticleLightCache, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.particle_air_collision", cfg::isParticleAirCollision, cfg::setParticleAirCollision, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.particle_parallel_extract", cfg::isParticleParallelExtract, cfg::setParticleParallelExtract, high);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.zero_vanilla_builder_pool", cfg::isZeroVanillaBuilderPool, cfg::setZeroVanillaBuilderPool, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.texture_tick_defer", cfg::isTextureTickDefer, cfg::setTextureTickDefer, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.animated_sprite_order", cfg::isAnimatedSpriteOrder, cfg::setAnimatedSpriteOrder, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.client_light_budget", cfg::isClientLightBudget, cfg::setClientLightBudget, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.occlusion_profit_gate", cfg::isOcclusionProfitGate, cfg::setOcclusionProfitGate, high);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.background_vertex_copy", cfg::isBackgroundVertexCopy, cfg::setBackgroundVertexCopy, med);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.recycle_polling_skip", cfg::isRecyclePollingSkip, cfg::setRecyclePollingSkip, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.mod_compat_xaero", cfg::isModCompatXaero, cfg::setModCompatXaero, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.mod_compat_skin_layers", cfg::isModCompatSkinLayers, cfg::setModCompatSkinLayers, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.mod_compat_scalable_lux", cfg::isModCompatScalableLux, cfg::setModCompatScalableLux, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.mod_compat_lamb_dyn_lights", cfg::isModCompatLambDynLights, cfg::setModCompatLambDynLights, low);
        addOptBool(allRows, options, modOpts, "options.gl4dx12.mod_compat_particle_core", cfg::isModCompatParticleCore, cfg::setModCompatParticleCore, low);
    }

    private static void addAnimationRows(List<Row> allRows, Options options,
                                         VideoSettingsOptions m) {
        Dx12GlassUi.ImpactLevel low = Dx12GlassUi.ImpactLevel.LOW;
        Dx12GlassUi.ImpactLevel med = Dx12GlassUi.ImpactLevel.MEDIUM;

        addRow(allRows, options, m, Category.ANIMATIONS, m.animBlocksMasterOption, "options.gl4dx12.anim_blocks_master", med);
        addRow(allRows, options, m, Category.ANIMATIONS, m.animWaterStillOption, "options.gl4dx12.anim_water_still", med);
        addRow(allRows, options, m, Category.ANIMATIONS, m.animWaterFlowOption, "options.gl4dx12.anim_water_flow", med);
        addRow(allRows, options, m, Category.ANIMATIONS, m.animLavaStillOption, "options.gl4dx12.anim_lava_still", low);
        addRow(allRows, options, m, Category.ANIMATIONS, m.animLavaFlowOption, "options.gl4dx12.anim_lava_flow", low);
        addRow(allRows, options, m, Category.ANIMATIONS, m.animFireOption, "options.gl4dx12.anim_fire", low);
        addRow(allRows, options, m, Category.ANIMATIONS, m.animPortalOption, "options.gl4dx12.anim_portal", low);
        addRow(allRows, options, m, Category.ANIMATIONS, m.animSculkOption, "options.gl4dx12.anim_sculk", low);
    }

    private static void addParticleRows(List<Row> allRows, Options options,
                                        VideoSettingsOptions m) {
        Dx12GlassUi.ImpactLevel low = Dx12GlassUi.ImpactLevel.LOW;
        Dx12GlassUi.ImpactLevel med = Dx12GlassUi.ImpactLevel.MEDIUM;
        Dx12GlassUi.ImpactLevel high = Dx12GlassUi.ImpactLevel.HIGH;

        addRow(allRows, options, m, Category.PARTICLES, m.particlesMasterOption, "options.gl4dx12.particles_master", high);
        addRow(allRows, options, m, Category.PARTICLES, m.particleBlockBreakOption, "options.gl4dx12.particle_block_break", med);
        addRow(allRows, options, m, Category.PARTICLES, m.particleBlockBreakingOption, "options.gl4dx12.particle_block_breaking", low);
        addRow(allRows, options, m, Category.PARTICLES, m.particleRainSplashOption, "options.gl4dx12.particle_rain_splash", med);
    }

    private static void addDetailRows(List<Row> allRows, Options options,
                                      VideoSettingsOptions m) {
        Dx12Config cfg = Dx12Config.getInstance();
        Dx12GlassUi.ImpactLevel low = Dx12GlassUi.ImpactLevel.LOW;
        Dx12GlassUi.ImpactLevel med = Dx12GlassUi.ImpactLevel.MEDIUM;

        addRow(allRows, options, m, Category.DETAILS, m.fogMasterOption, "options.gl4dx12.fog_master", med);
        addRow(allRows, options, m, Category.DETAILS, m.fogOverworldOption, "options.gl4dx12.fog_overworld", low);
        addRow(allRows, options, m, Category.DETAILS, m.fogNetherOption, "options.gl4dx12.fog_nether", low);
        addRow(allRows, options, m, Category.DETAILS, m.fogEndOption, "options.gl4dx12.fog_end", low);
        addRow(allRows, options, m, Category.DETAILS, m.fogWaterOption, "options.gl4dx12.fog_water", low);
        addRow(allRows, options, m, Category.DETAILS, m.fogLavaOption, "options.gl4dx12.fog_lava", low);
        addRow(allRows, options, m, Category.DETAILS, m.fogPowderSnowOption, "options.gl4dx12.fog_powder_snow", low);

        addDetailBool(allRows, options, m, "options.gl4dx12.render_item_frame", cfg::isRenderItemFrame, cfg::setRenderItemFrame, med);
        addDetailBool(allRows, options, m, "options.gl4dx12.render_armor_stand", cfg::isRenderArmorStand, cfg::setRenderArmorStand, med);
        addDetailBool(allRows, options, m, "options.gl4dx12.render_painting", cfg::isRenderPainting, cfg::setRenderPainting, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.render_piston", cfg::isRenderPiston, cfg::setRenderPiston, med);
        addRow(allRows, options, m, Category.DETAILS, m.renderBeaconBeamOption, "options.gl4dx12.render_beacon_beam", low);
        addRow(allRows, options, m, Category.DETAILS, m.beaconBeamMaxHeightOption, "options.gl4dx12.beacon_beam_max_height", low);
        addDetailBool(allRows, options, m, "options.gl4dx12.render_player_name_tag", cfg::isRenderPlayerNameTag, cfg::setRenderPlayerNameTag, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.render_armor_stand_name_tag", cfg::isRenderArmorStandNameTag, cfg::setRenderArmorStandNameTag, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.render_item_frame_name_tag", cfg::isRenderItemFrameNameTag, cfg::setRenderItemFrameNameTag, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.sky_sun", cfg::isSkySun, cfg::setSkySun, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.sky_moon", cfg::isSkyMoon, cfg::setSkyMoon, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.sky_stars", cfg::isSkyStars, cfg::setSkyStars, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.sky_gradient", cfg::isSkyGradient, cfg::setSkyGradient, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.render_rain_snow", cfg::isRenderRainSnow, cfg::setRenderRainSnow, med);
        addDetailBool(allRows, options, m, "options.gl4dx12.biome_colors", cfg::isBiomeColors, cfg::setBiomeColors, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.instant_sneak", cfg::isInstantSneak, cfg::setInstantSneak, low);
        addDetailBool(allRows, options, m, "options.gl4dx12.prevent_post_shaders", cfg::isPreventPostShaders, cfg::setPreventPostShaders, med);
    }

    private static List<OptionInstance<?>> upscalingOptions(VideoSettingsOptions m) {
        return List.of(m.renderScaleOption, m.upscaleModeOption,
            m.upscaleSharpnessOption, m.dlssSrOption, m.dlssQualityOption,
            m.dlssPresetOption, m.dlssFgOption, m.dlssFgFramesOption,
            m.xessSrOption, m.xessQualityOption,
            m.frameGenOption, m.frameGenFramesOption, m.frameGenStrengthOption,
            m.lodEnabledOption, m.lodDistanceOption, m.lodQualityOption);
    }

    private static List<OptionInstance<?>> displayOptions(Options o, VideoSettingsOptions m) {
        return List.of(m.fullscreenResolution, o.framerateLimit(), o.enableVsync(),
            m.reflexModeOption, m.reflexBackendOption, m.reflexOffsetOption,
            o.inactivityFpsLimit(), m.showFpsOption, o.guiScale(), o.fullscreen(),
            o.exclusiveFullscreen(), o.gamma(), o.preferredGraphicsBackend());
    }

    private static List<OptionInstance<?>> qualityOptions(Options o, VideoSettingsOptions m) {
        return List.of(o.graphicsPreset(), o.biomeBlendRadius(), o.renderDistance(),
            o.prioritizeChunkUpdates(), o.simulationDistance(), o.ambientOcclusion(),
            o.cloudStatus(), o.particles(), o.mipmapLevels(), o.entityShadows(),
            o.entityDistanceScaling(), o.menuBackgroundBlurriness(), o.cloudRange(),
            o.cutoutLeaves(), o.improvedTransparency(), o.textureFiltering(),
            o.maxAnisotropyBit(), o.weatherRadius(),
            m.cullLeavesCrossSpeciesOption, m.cullMangroveRootsOption,
            m.staticBeCacheOption);
    }

    private static List<OptionInstance<?>> preferenceOptions(Options o, VideoSettingsOptions m) {
        return List.of(o.showAutosaveIndicator(), o.vignette(), o.attackIndicator(),
            o.chunkSectionFadeInTime(), m.tuneVanillaThreadPrioritiesOption);
    }
}
