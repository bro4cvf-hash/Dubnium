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
 * Builds all categorized video setting rows with clear inline section headers.
 */
final class VideoSettingsRowBuilder {
    private VideoSettingsRowBuilder() {
    }

    static void buildRows(List<Row> allRows, Options options, VideoSettingsOptions modOpts) {
        allRows.clear();
        addDisplayRows(allRows, options, modOpts);
        addQualityRows(allRows, options, modOpts);
        addUpscalingRows(allRows, options, modOpts);
        addOptimizationRows(allRows, options, modOpts);
        addTrashPcRows(allRows, options, modOpts);
        addAnimationRows(allRows, options, modOpts);
        addParticleRows(allRows, options, modOpts);
        addDetailRows(allRows, options, modOpts);
        addPreferenceRows(allRows, options, modOpts);
    }

    private static void addPlain(List<Row> all, Options o, VideoSettingsOptions m,
                                 Category cat, String section, OptionInstance<?> opt) {
        all.add(new Row(opt, cat, section, o, m));
    }

    private static void addRow(List<Row> all, Options o, VideoSettingsOptions m,
                               Category cat, String section, OptionInstance<?> opt,
                               String key, Dx12GlassUi.ImpactLevel impact) {
        all.add(new Row(opt, cat, section, key + ".tooltip", impact, o, m));
    }

    private static void addOpt(List<Row> all, Options o, VideoSettingsOptions m,
                               String section, String key, Supplier<Boolean> get,
                               Consumer<Boolean> set, Dx12GlassUi.ImpactLevel impact) {
        addRow(all, o, m, Category.OPTIMIZATIONS, section,
            VideoSettingsLabels.boolOpt(key, get, set), key, impact);
    }

    private static void addTrashPc(List<Row> all, Options o, VideoSettingsOptions m,
                                   String section, String key, Supplier<Boolean> get,
                                   Consumer<Boolean> set, Dx12GlassUi.ImpactLevel impact) {
        addRow(all, o, m, Category.TRASH_PC, section,
            VideoSettingsLabels.boolOpt(key, get, set), key, impact);
    }

    private static void addDetail(List<Row> all, Options o, VideoSettingsOptions m,
                                  String section, String key, Supplier<Boolean> get,
                                  Consumer<Boolean> set, Dx12GlassUi.ImpactLevel impact) {
        addRow(all, o, m, Category.DETAILS, section,
            VideoSettingsLabels.boolOpt(key, get, set), key, impact);
    }

    private static void addDisplayRows(List<Row> all, Options o, VideoSettingsOptions m) {
        Category c = Category.DISPLAY;
        addPlain(all, o, m, c, "Window", m.fullscreenResolution);
        addPlain(all, o, m, c, "Window", o.fullscreen());
        addPlain(all, o, m, c, "Window", o.exclusiveFullscreen());
        addPlain(all, o, m, c, "Window", o.guiScale());
        addPlain(all, o, m, c, "Frame Rate & Sync", o.framerateLimit());
        addPlain(all, o, m, c, "Frame Rate & Sync", o.enableVsync());
        addPlain(all, o, m, c, "Frame Rate & Sync", o.inactivityFpsLimit());
        addPlain(all, o, m, c, "Low Latency (Reflex)", m.reflexModeOption);
        addPlain(all, o, m, c, "Low Latency (Reflex)", m.reflexBackendOption);
        addPlain(all, o, m, c, "Low Latency (Reflex)", m.reflexOffsetOption);
        addPlain(all, o, m, c, "Display & Backend", o.gamma());
        addPlain(all, o, m, c, "Display & Backend", m.showFpsOption);
        addPlain(all, o, m, c, "Display & Backend", o.preferredGraphicsBackend());
    }

    private static void addQualityRows(List<Row> all, Options o, VideoSettingsOptions m) {
        Category c = Category.QUALITY;
        addPlain(all, o, m, c, "Preset & Distance", o.graphicsPreset());
        addPlain(all, o, m, c, "Preset & Distance", o.renderDistance());
        addPlain(all, o, m, c, "Preset & Distance", o.simulationDistance());
        addPlain(all, o, m, c, "Preset & Distance", o.prioritizeChunkUpdates());
        addPlain(all, o, m, c, "Lighting & Atmosphere", o.ambientOcclusion());
        addPlain(all, o, m, c, "Lighting & Atmosphere", o.biomeBlendRadius());
        addPlain(all, o, m, c, "Lighting & Atmosphere", o.cloudStatus());
        addPlain(all, o, m, c, "Lighting & Atmosphere", o.cloudRange());
        addPlain(all, o, m, c, "Lighting & Atmosphere", o.particles());
        addPlain(all, o, m, c, "Lighting & Atmosphere", o.weatherRadius());
        addPlain(all, o, m, c, "Lighting & Atmosphere", o.menuBackgroundBlurriness());
        addPlain(all, o, m, c, "Textures & Entities", o.mipmapLevels());
        addPlain(all, o, m, c, "Textures & Entities", o.textureFiltering());
        addPlain(all, o, m, c, "Textures & Entities", o.maxAnisotropyBit());
        addPlain(all, o, m, c, "Textures & Entities", o.cutoutLeaves());
        addPlain(all, o, m, c, "Textures & Entities", o.improvedTransparency());
        addPlain(all, o, m, c, "Textures & Entities", o.entityShadows());
        addPlain(all, o, m, c, "Textures & Entities", o.entityDistanceScaling());
        addPlain(all, o, m, c, "Culling & Cache", m.cullLeavesCrossSpeciesOption);
        addPlain(all, o, m, c, "Culling & Cache", m.cullMangroveRootsOption);
        addPlain(all, o, m, c, "Culling & Cache", m.staticBeCacheOption);
    }

    private static void addUpscalingRows(List<Row> all, Options o, VideoSettingsOptions m) {
        Category c = Category.UPSCALING;
        addPlain(all, o, m, c, "Resolution & Scaling", m.renderScaleOption);
        addPlain(all, o, m, c, "Resolution & Scaling", m.upscaleModeOption);
        addPlain(all, o, m, c, "Resolution & Scaling", m.upscaleSharpnessOption);
        addPlain(all, o, m, c, "NVIDIA DLSS", m.dlssSrOption);
        addPlain(all, o, m, c, "NVIDIA DLSS", m.dlssQualityOption);
        addPlain(all, o, m, c, "NVIDIA DLSS", m.dlssPresetOption);
        addPlain(all, o, m, c, "NVIDIA DLSS", m.dlssFgOption);
        addPlain(all, o, m, c, "NVIDIA DLSS", m.dlssFgFramesOption);
        addPlain(all, o, m, c, "Intel XeSS", m.xessSrOption);
        addPlain(all, o, m, c, "Intel XeSS", m.xessQualityOption);
        addPlain(all, o, m, c, "Built-in Frame Generation", m.frameGenOption);
        addPlain(all, o, m, c, "Built-in Frame Generation", m.frameGenFramesOption);
        addPlain(all, o, m, c, "Built-in Frame Generation", m.frameGenStrengthOption);
        addPlain(all, o, m, c, "Distant LOD", m.lodEnabledOption);
        addPlain(all, o, m, c, "Distant LOD", m.lodDistanceOption);
        addPlain(all, o, m, c, "Distant LOD", m.lodQualityOption);
    }

    private static void addOptimizationRows(List<Row> all, Options o, VideoSettingsOptions m) {
        Dx12Config cfg = Dx12Config.getInstance();
        Dx12GlassUi.ImpactLevel low = Dx12GlassUi.ImpactLevel.LOW;
        Dx12GlassUi.ImpactLevel med = Dx12GlassUi.ImpactLevel.MEDIUM;
        Dx12GlassUi.ImpactLevel high = Dx12GlassUi.ImpactLevel.HIGH;

        addOpt(all, o, m, "Terrain & Sky", "options.gl4dx12.terrain_rgss", cfg::isTerrainRgss, cfg::setTerrainRgss, low);
        addOpt(all, o, m, "Terrain & Sky", "options.gl4dx12.deferred_sky", cfg::isDeferredSky, cfg::setDeferredSky, med);
        addOpt(all, o, m, "Terrain & Sky", "options.gl4dx12.nearest_plane_quad_sort", cfg::isNearestPlaneQuadSort, cfg::setNearestPlaneQuadSort, med);
        addOpt(all, o, m, "Terrain & Sky", "options.gl4dx12.fancy_cloud_prepass", cfg::isFancyCloudPrepass, cfg::setFancyCloudPrepass, med);
        addOpt(all, o, m, "Terrain & Sky", "options.gl4dx12.enclosed_fluid_cull", cfg::isEnclosedFluidCull, cfg::setEnclosedFluidCull, med);
        addOpt(all, o, m, "Terrain & Sky", "options.gl4dx12.pane_cap_cull", cfg::isPaneCapCull, cfg::setPaneCapCull, low);
        addOpt(all, o, m, "Terrain & Sky", "options.gl4dx12.full_cube_shape_canon", cfg::isFullCubeShapeCanon, cfg::setFullCubeShapeCanon, low);
        addOpt(all, o, m, "Terrain & Sky", "options.gl4dx12.cube_model_shared_verts", cfg::isCubeModelSharedVerts, cfg::setCubeModelSharedVerts, low);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.entity_renderer_cache", cfg::isEntityRendererCache, cfg::setEntityRendererCache, med);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.be_light_cache", cfg::isBeLightCache, cfg::setBeLightCache, med);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.entity_shadow_cache", cfg::isEntityShadowCache, cfg::setEntityShadowCache, med);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.cull_box_memo", cfg::isCullBoxMemo, cfg::setCullBoxMemo, med);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.entity_state_reuse", cfg::isEntityStateReuse, cfg::setEntityStateReuse, med);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.idle_be_ticks", cfg::isIdleBeTicks, cfg::setIdleBeTicks, med);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.gui_item_glint_split", cfg::isGuiItemGlintSplit, cfg::setGuiItemGlintSplit, low);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.text_effect_merge", cfg::isTextEffectMerge, cfg::setTextEffectMerge, low);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.debug_chart_merge", cfg::isDebugChartMerge, cfg::setDebugChartMerge, low);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.font_anti_thrash", cfg::isFontAntiThrash, cfg::setFontAntiThrash, med);
        addOpt(all, o, m, "Entities & UI", "options.gl4dx12.outline_scissor", cfg::isOutlineScissor, cfg::setOutlineScissor, low);
        addOpt(all, o, m, "Particles & Textures", "options.gl4dx12.particle_corner_cache", cfg::isParticleCornerCache, cfg::setParticleCornerCache, med);
        addOpt(all, o, m, "Particles & Textures", "options.gl4dx12.particle_light_cache", cfg::isParticleLightCache, cfg::setParticleLightCache, med);
        addOpt(all, o, m, "Particles & Textures", "options.gl4dx12.particle_air_collision", cfg::isParticleAirCollision, cfg::setParticleAirCollision, med);
        addOpt(all, o, m, "Particles & Textures", "options.gl4dx12.particle_parallel_extract", cfg::isParticleParallelExtract, cfg::setParticleParallelExtract, high);
        addOpt(all, o, m, "Particles & Textures", "options.gl4dx12.animated_sprite_order", cfg::isAnimatedSpriteOrder, cfg::setAnimatedSpriteOrder, low);
        addOpt(all, o, m, "Particles & Textures", "options.gl4dx12.animate_only_visible", cfg::isAnimateOnlyVisible, cfg::setAnimateOnlyVisible, med);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.submit_pose_pool", cfg::isSubmitPosePool, cfg::setSubmitPosePool, low);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.block_state_cache_batch", cfg::isBlockStateCacheBatch, cfg::setBlockStateCacheBatch, med);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.zip_pack_index", cfg::isZipPackIndex, cfg::setZipPackIndex, low);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.vector_interner", cfg::isVectorInterner, cfg::setVectorInterner, low);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.buffer_geometric_growth", cfg::isBufferGeometricGrowth, cfg::setBufferGeometricGrowth, low);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.opaque_batch_pipeline_sort", cfg::isOpaqueBatchPipelineSort, cfg::setOpaqueBatchPipelineSort, high);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.render_type_hash_lookup", cfg::isRenderTypeHashLookup, cfg::setRenderTypeHashLookup, low);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.zero_vanilla_builder_pool", cfg::isZeroVanillaBuilderPool, cfg::setZeroVanillaBuilderPool, med);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.client_light_budget", cfg::isClientLightBudget, cfg::setClientLightBudget, med);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.occlusion_profit_gate", cfg::isOcclusionProfitGate, cfg::setOcclusionProfitGate, high);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.background_vertex_copy", cfg::isBackgroundVertexCopy, cfg::setBackgroundVertexCopy, med);
        addOpt(all, o, m, "Engine & Pipeline", "options.gl4dx12.recycle_polling_skip", cfg::isRecyclePollingSkip, cfg::setRecyclePollingSkip, low);
        addOpt(all, o, m, "Mod Compatibility", "options.gl4dx12.mod_compat_xaero", cfg::isModCompatXaero, cfg::setModCompatXaero, low);
        addOpt(all, o, m, "Mod Compatibility", "options.gl4dx12.mod_compat_skin_layers", cfg::isModCompatSkinLayers, cfg::setModCompatSkinLayers, low);
        addOpt(all, o, m, "Mod Compatibility", "options.gl4dx12.mod_compat_scalable_lux", cfg::isModCompatScalableLux, cfg::setModCompatScalableLux, low);
        addOpt(all, o, m, "Mod Compatibility", "options.gl4dx12.mod_compat_lamb_dyn_lights", cfg::isModCompatLambDynLights, cfg::setModCompatLambDynLights, low);
        addOpt(all, o, m, "Mod Compatibility", "options.gl4dx12.mod_compat_particle_core", cfg::isModCompatParticleCore, cfg::setModCompatParticleCore, low);
    }

    /**
     * Optimizations that trade visual fidelity for performance belong in Trash PC.
     * Keep zero-visual-loss optimizations in {@link #addOptimizationRows}.
     */
    private static void addTrashPcRows(List<Row> all, Options o, VideoSettingsOptions m) {
        Dx12Config cfg = Dx12Config.getInstance();
        Dx12GlassUi.ImpactLevel low = Dx12GlassUi.ImpactLevel.LOW;
        Dx12GlassUi.ImpactLevel med = Dx12GlassUi.ImpactLevel.MEDIUM;

        addTrashPc(all, o, m, "Visual Trade-off Opts", "options.gl4dx12.terrain_fade_in", cfg::isTerrainFadeIn, cfg::setTerrainFadeIn, low);
        addTrashPc(all, o, m, "Visual Trade-off Opts", "options.gl4dx12.weather_far_plane_cap", cfg::isWeatherFarPlaneCap, cfg::setWeatherFarPlaneCap, low);
        addTrashPc(all, o, m, "Visual Trade-off Opts", "options.gl4dx12.sprite_mip_release", cfg::isSpriteMipRelease, cfg::setSpriteMipRelease, low);
        addTrashPc(all, o, m, "Visual Trade-off Opts", "options.gl4dx12.texture_tick_defer", cfg::isTextureTickDefer, cfg::setTextureTickDefer, med);
    }

    private static void addAnimationRows(List<Row> all, Options o, VideoSettingsOptions m) {
        Category c = Category.ANIMATIONS;
        Dx12GlassUi.ImpactLevel low = Dx12GlassUi.ImpactLevel.LOW;
        Dx12GlassUi.ImpactLevel med = Dx12GlassUi.ImpactLevel.MEDIUM;
        addRow(all, o, m, c, "Block Animations", m.animBlocksMasterOption, "options.gl4dx12.anim_blocks_master", med);
        addRow(all, o, m, c, "Block Animations", m.animWaterStillOption, "options.gl4dx12.anim_water_still", med);
        addRow(all, o, m, c, "Block Animations", m.animWaterFlowOption, "options.gl4dx12.anim_water_flow", med);
        addRow(all, o, m, c, "Block Animations", m.animLavaStillOption, "options.gl4dx12.anim_lava_still", low);
        addRow(all, o, m, c, "Block Animations", m.animLavaFlowOption, "options.gl4dx12.anim_lava_flow", low);
        addRow(all, o, m, c, "Block Animations", m.animFireOption, "options.gl4dx12.anim_fire", low);
        addRow(all, o, m, c, "Block Animations", m.animPortalOption, "options.gl4dx12.anim_portal", low);
        addRow(all, o, m, c, "Block Animations", m.animSculkOption, "options.gl4dx12.anim_sculk", low);
    }

    private static void addParticleRows(List<Row> all, Options o, VideoSettingsOptions m) {
        Category c = Category.PARTICLES;
        Dx12GlassUi.ImpactLevel low = Dx12GlassUi.ImpactLevel.LOW;
        Dx12GlassUi.ImpactLevel med = Dx12GlassUi.ImpactLevel.MEDIUM;
        Dx12GlassUi.ImpactLevel high = Dx12GlassUi.ImpactLevel.HIGH;
        addRow(all, o, m, c, "Particle Toggles", m.particlesMasterOption, "options.gl4dx12.particles_master", high);
        addRow(all, o, m, c, "Particle Toggles", m.particleBlockBreakOption, "options.gl4dx12.particle_block_break", med);
        addRow(all, o, m, c, "Particle Toggles", m.particleBlockBreakingOption, "options.gl4dx12.particle_block_breaking", low);
        addRow(all, o, m, c, "Particle Toggles", m.particleRainSplashOption, "options.gl4dx12.particle_rain_splash", med);
    }

    private static void addDetailRows(List<Row> all, Options o, VideoSettingsOptions m) {
        Dx12Config cfg = Dx12Config.getInstance();
        Dx12GlassUi.ImpactLevel low = Dx12GlassUi.ImpactLevel.LOW;
        Dx12GlassUi.ImpactLevel med = Dx12GlassUi.ImpactLevel.MEDIUM;
        addRow(all, o, m, Category.DETAILS, "Fog", m.fogMasterOption, "options.gl4dx12.fog_master", med);
        addRow(all, o, m, Category.DETAILS, "Fog", m.fogOverworldOption, "options.gl4dx12.fog_overworld", low);
        addRow(all, o, m, Category.DETAILS, "Fog", m.fogNetherOption, "options.gl4dx12.fog_nether", low);
        addRow(all, o, m, Category.DETAILS, "Fog", m.fogEndOption, "options.gl4dx12.fog_end", low);
        addRow(all, o, m, Category.DETAILS, "Fog", m.fogWaterOption, "options.gl4dx12.fog_water", low);
        addRow(all, o, m, Category.DETAILS, "Fog", m.fogLavaOption, "options.gl4dx12.fog_lava", low);
        addRow(all, o, m, Category.DETAILS, "Fog", m.fogPowderSnowOption, "options.gl4dx12.fog_powder_snow", low);
        addDetail(all, o, m, "Entities & Name Tags", "options.gl4dx12.render_item_frame", cfg::isRenderItemFrame, cfg::setRenderItemFrame, med);
        addDetail(all, o, m, "Entities & Name Tags", "options.gl4dx12.render_armor_stand", cfg::isRenderArmorStand, cfg::setRenderArmorStand, med);
        addDetail(all, o, m, "Entities & Name Tags", "options.gl4dx12.render_painting", cfg::isRenderPainting, cfg::setRenderPainting, low);
        addDetail(all, o, m, "Entities & Name Tags", "options.gl4dx12.render_piston", cfg::isRenderPiston, cfg::setRenderPiston, med);
        addRow(all, o, m, Category.DETAILS, "Entities & Name Tags", m.renderBeaconBeamOption, "options.gl4dx12.render_beacon_beam", low);
        addRow(all, o, m, Category.DETAILS, "Entities & Name Tags", m.beaconBeamMaxHeightOption, "options.gl4dx12.beacon_beam_max_height", low);
        addDetail(all, o, m, "Entities & Name Tags", "options.gl4dx12.render_player_name_tag", cfg::isRenderPlayerNameTag, cfg::setRenderPlayerNameTag, low);
        addDetail(all, o, m, "Entities & Name Tags", "options.gl4dx12.render_armor_stand_name_tag", cfg::isRenderArmorStandNameTag, cfg::setRenderArmorStandNameTag, low);
        addDetail(all, o, m, "Entities & Name Tags", "options.gl4dx12.render_item_frame_name_tag", cfg::isRenderItemFrameNameTag, cfg::setRenderItemFrameNameTag, low);
        addDetail(all, o, m, "Sky & Effects", "options.gl4dx12.sky_sun", cfg::isSkySun, cfg::setSkySun, low);
        addDetail(all, o, m, "Sky & Effects", "options.gl4dx12.sky_moon", cfg::isSkyMoon, cfg::setSkyMoon, low);
        addDetail(all, o, m, "Sky & Effects", "options.gl4dx12.sky_stars", cfg::isSkyStars, cfg::setSkyStars, low);
        addDetail(all, o, m, "Sky & Effects", "options.gl4dx12.sky_gradient", cfg::isSkyGradient, cfg::setSkyGradient, low);
        addDetail(all, o, m, "Sky & Effects", "options.gl4dx12.render_rain_snow", cfg::isRenderRainSnow, cfg::setRenderRainSnow, med);
        addDetail(all, o, m, "Sky & Effects", "options.gl4dx12.biome_colors", cfg::isBiomeColors, cfg::setBiomeColors, low);
        addDetail(all, o, m, "Sky & Effects", "options.gl4dx12.instant_sneak", cfg::isInstantSneak, cfg::setInstantSneak, low);
        addDetail(all, o, m, "Sky & Effects", "options.gl4dx12.prevent_post_shaders", cfg::isPreventPostShaders, cfg::setPreventPostShaders, med);
    }

    private static void addPreferenceRows(List<Row> all, Options o, VideoSettingsOptions m) {
        Category c = Category.PREFERENCES;
        addPlain(all, o, m, c, "Interface & Visuals", o.showAutosaveIndicator());
        addPlain(all, o, m, c, "Interface & Visuals", o.vignette());
        addPlain(all, o, m, c, "Interface & Visuals", o.attackIndicator());
        addPlain(all, o, m, c, "Interface & Visuals", o.chunkSectionFadeInTime());
        addPlain(all, o, m, c, "Threading", m.tuneVanillaThreadPrioritiesOption);
    }
}
