package com.xgdt.dx12.config;

/**
 * Wave 0A: Perf / Engine toggles (part B: sky, vis, terrain, mod compat, item frame, biome blend).
 */
final class Dx12ConfigPerfB {
    private static final String KEY_DEFERRED_SKY = "deferredSky";
    private static final String KEY_FANCY_CLOUD_PREPASS = "fancyCloudPrepass";
    private static final String KEY_VIS_SET_LONG = "visSetLong";
    private static final String KEY_NEAREST_PLANE_QUAD_SORT = "nearestPlaneQuadSort";
    private static final String KEY_ZERO_VANILLA_BUILDER_POOL = "zeroVanillaBuilderPool";
    private static final String KEY_TEXTURE_TICK_DEFER = "textureTickDefer";
    private static final String KEY_ANIMATED_SPRITE_ORDER = "animatedSpriteOrder";
    private static final String KEY_ANIMATE_ONLY_VISIBLE = "animateOnlyVisible";
    private static final String KEY_CLIENT_LIGHT_BUDGET = "clientLightBudget";
    private static final String KEY_OCCLUSION_PROFIT_GATE = "occlusionProfitGate";
    private static final String KEY_BACKGROUND_VERTEX_COPY = "backgroundVertexCopy";
    private static final String KEY_RECYCLE_POLLING_SKIP = "recyclePollingSkip";
    private static final String KEY_TERRAIN_RGSS = "terrainRgss";
    private static final String KEY_TERRAIN_FADE_IN = "terrainFadeIn";
    private static final String KEY_MOD_COMPAT_XAERO = "modCompatXaero";
    private static final String KEY_MOD_COMPAT_SKIN_LAYERS = "modCompatSkinLayers";
    private static final String KEY_MOD_COMPAT_SCALABLE_LUX = "modCompatScalableLux";
    private static final String KEY_MOD_COMPAT_LAMB_DYN_LIGHTS = "modCompatLambDynLights";
    private static final String KEY_MOD_COMPAT_PARTICLE_CORE = "modCompatParticleCore";
    private static final String KEY_ITEM_FRAME_LOD = "itemFrameLod";
    private static final String KEY_ITEM_FRAME_LOD_DIST = "itemFrameLodDist";
    private static final String KEY_ITEM_FRAME_BACKFACE_CULL = "itemFrameBackfaceCull";
    private static final String KEY_BEACON_FRUSTUM_CULL = "beaconFrustumCull";
    private static final String KEY_END_GATEWAY_CULL = "endGatewayCull";
    private static final String KEY_WEATHER_FRUSTUM_CULL = "weatherFrustumCull";
    private static final String KEY_BIOME_BLEND_FAST = "biomeBlendFast";
    private static final String KEY_BIOME_BLEND_OKLAB = "biomeBlendOklab";
    private static final String KEY_BIOME_BLEND_RADIUS = "biomeBlendRadius";
    private static final String KEY_DISABLE_SUPERSEDED_MODS = "disableSupersededMods";

    private final Dx12ConfigStore store;

    private volatile boolean deferredSky = true;
    private volatile boolean fancyCloudPrepass = true;
    private volatile boolean visSetLong = true;
    private volatile boolean nearestPlaneQuadSort = true;
    private volatile boolean zeroVanillaBuilderPool = true;
    private volatile boolean textureTickDefer = true;
    private volatile boolean animatedSpriteOrder = true;
    private volatile boolean animateOnlyVisible = true;
    private volatile boolean clientLightBudget = false;
    private volatile boolean occlusionProfitGate = false;
    private volatile boolean backgroundVertexCopy = true;
    private volatile boolean recyclePollingSkip = true;
    private volatile boolean terrainRgss = false;
    private volatile boolean terrainFadeIn = false;
    private volatile boolean modCompatXaero = true;
    private volatile boolean modCompatSkinLayers = true;
    private volatile boolean modCompatScalableLux = true;
    private volatile boolean modCompatLambDynLights = true;
    private volatile boolean modCompatParticleCore = true;
    private volatile boolean itemFrameLod = true;
    private volatile int itemFrameLodDist = 32;
    private volatile boolean itemFrameBackfaceCull = true;
    private volatile boolean beaconFrustumCull = true;
    private volatile boolean endGatewayCull = true;
    private volatile boolean weatherFrustumCull = true;
    private volatile boolean biomeBlendFast = true;
    private volatile boolean biomeBlendOklab = true;
    /** 0 = follow vanilla options.biomeBlendRadius(); 1..14 = override (up to 29x29 blend). */
    private volatile int biomeBlendRadius = 0;
    private volatile boolean disableSupersededMods = true;

    Dx12ConfigPerfB(Dx12ConfigStore store) {
        this.store = store;
    }

    boolean isDeferredSky() { return deferredSky; }
    void setDeferredSky(boolean v) { deferredSky = v; store.setBool(KEY_DEFERRED_SKY, v); }
    boolean isFancyCloudPrepass() { return fancyCloudPrepass; }
    void setFancyCloudPrepass(boolean v) { fancyCloudPrepass = v; store.setBool(KEY_FANCY_CLOUD_PREPASS, v); }
    boolean isVisSetLong() { return visSetLong; }
    void setVisSetLong(boolean v) { visSetLong = v; store.setBool(KEY_VIS_SET_LONG, v); }
    boolean isNearestPlaneQuadSort() { return nearestPlaneQuadSort; }
    void setNearestPlaneQuadSort(boolean v) { nearestPlaneQuadSort = v; store.setBool(KEY_NEAREST_PLANE_QUAD_SORT, v); }
    boolean isZeroVanillaBuilderPool() { return zeroVanillaBuilderPool; }
    void setZeroVanillaBuilderPool(boolean v) { zeroVanillaBuilderPool = v; store.setBool(KEY_ZERO_VANILLA_BUILDER_POOL, v); }
    boolean isTextureTickDefer() { return textureTickDefer; }
    void setTextureTickDefer(boolean v) { textureTickDefer = v; store.setBool(KEY_TEXTURE_TICK_DEFER, v); }
    boolean isAnimatedSpriteOrder() { return animatedSpriteOrder; }
    void setAnimatedSpriteOrder(boolean v) { animatedSpriteOrder = v; store.setBool(KEY_ANIMATED_SPRITE_ORDER, v); }
    boolean isAnimateOnlyVisible() { return animateOnlyVisible; }
    void setAnimateOnlyVisible(boolean v) { animateOnlyVisible = v; store.setBool(KEY_ANIMATE_ONLY_VISIBLE, v); }
    boolean isClientLightBudget() { return clientLightBudget; }
    void setClientLightBudget(boolean v) { clientLightBudget = v; store.setBool(KEY_CLIENT_LIGHT_BUDGET, v); }
    boolean isOcclusionProfitGate() { return occlusionProfitGate; }
    void setOcclusionProfitGate(boolean v) { occlusionProfitGate = v; store.setBool(KEY_OCCLUSION_PROFIT_GATE, v); }
    boolean isBackgroundVertexCopy() { return backgroundVertexCopy; }
    void setBackgroundVertexCopy(boolean v) { backgroundVertexCopy = v; store.setBool(KEY_BACKGROUND_VERTEX_COPY, v); }
    boolean isRecyclePollingSkip() { return recyclePollingSkip; }
    void setRecyclePollingSkip(boolean v) { recyclePollingSkip = v; store.setBool(KEY_RECYCLE_POLLING_SKIP, v); }
    boolean isTerrainRgss() { return terrainRgss; }
    void setTerrainRgss(boolean v) { terrainRgss = v; store.setBool(KEY_TERRAIN_RGSS, v); }
    boolean isTerrainFadeIn() { return terrainFadeIn; }
    void setTerrainFadeIn(boolean v) { terrainFadeIn = v; store.setBool(KEY_TERRAIN_FADE_IN, v); }
    boolean isModCompatXaero() { return modCompatXaero; }
    void setModCompatXaero(boolean v) { modCompatXaero = v; store.setBool(KEY_MOD_COMPAT_XAERO, v); }
    boolean isModCompatSkinLayers() { return modCompatSkinLayers; }
    void setModCompatSkinLayers(boolean v) { modCompatSkinLayers = v; store.setBool(KEY_MOD_COMPAT_SKIN_LAYERS, v); }
    boolean isModCompatScalableLux() { return modCompatScalableLux; }
    void setModCompatScalableLux(boolean v) { modCompatScalableLux = v; store.setBool(KEY_MOD_COMPAT_SCALABLE_LUX, v); }
    boolean isModCompatLambDynLights() { return modCompatLambDynLights; }
    void setModCompatLambDynLights(boolean v) { modCompatLambDynLights = v; store.setBool(KEY_MOD_COMPAT_LAMB_DYN_LIGHTS, v); }
    boolean isModCompatParticleCore() { return modCompatParticleCore; }
    void setModCompatParticleCore(boolean v) { modCompatParticleCore = v; store.setBool(KEY_MOD_COMPAT_PARTICLE_CORE, v); }
    boolean isItemFrameLod() { return itemFrameLod; }
    void setItemFrameLod(boolean v) { itemFrameLod = v; store.setBool(KEY_ITEM_FRAME_LOD, v); }
    int getItemFrameLodDist() { return itemFrameLodDist; }
    void setItemFrameLodDist(int dist) {
        itemFrameLodDist = Math.max(8, Math.min(128, dist));
        store.setInt(KEY_ITEM_FRAME_LOD_DIST, itemFrameLodDist);
    }
    boolean isItemFrameBackfaceCull() { return itemFrameBackfaceCull; }
    void setItemFrameBackfaceCull(boolean v) { itemFrameBackfaceCull = v; store.setBool(KEY_ITEM_FRAME_BACKFACE_CULL, v); }
    boolean isBeaconFrustumCull() { return beaconFrustumCull; }
    void setBeaconFrustumCull(boolean v) { beaconFrustumCull = v; store.setBool(KEY_BEACON_FRUSTUM_CULL, v); }
    boolean isEndGatewayCull() { return endGatewayCull; }
    void setEndGatewayCull(boolean v) { endGatewayCull = v; store.setBool(KEY_END_GATEWAY_CULL, v); }
    boolean isWeatherFrustumCull() { return weatherFrustumCull; }
    void setWeatherFrustumCull(boolean v) { weatherFrustumCull = v; store.setBool(KEY_WEATHER_FRUSTUM_CULL, v); }
    boolean isBiomeBlendFast() { return biomeBlendFast; }
    void setBiomeBlendFast(boolean v) { biomeBlendFast = v; store.setBool(KEY_BIOME_BLEND_FAST, v); }
    boolean isBiomeBlendOklab() { return biomeBlendOklab; }
    void setBiomeBlendOklab(boolean v) { biomeBlendOklab = v; store.setBool(KEY_BIOME_BLEND_OKLAB, v); }
    int getBiomeBlendRadius() { return biomeBlendRadius; }
    void setBiomeBlendRadius(int radius) {
        biomeBlendRadius = Math.max(0, Math.min(14, radius));
        store.setInt(KEY_BIOME_BLEND_RADIUS, biomeBlendRadius);
    }
    boolean isDisableSupersededMods() { return disableSupersededMods; }
    void setDisableSupersededMods(boolean v) { disableSupersededMods = v; store.setBool(KEY_DISABLE_SUPERSEDED_MODS, v); }

    void loadFromProps() {
        deferredSky = store.loadBoolWithSysProp(KEY_DEFERRED_SKY, true);
        fancyCloudPrepass = store.loadBoolWithSysProp(KEY_FANCY_CLOUD_PREPASS, true);
        visSetLong = store.loadBoolWithSysProp(KEY_VIS_SET_LONG, true);
        nearestPlaneQuadSort = store.loadBoolWithSysProp(KEY_NEAREST_PLANE_QUAD_SORT, true);
        zeroVanillaBuilderPool = store.loadBoolWithSysProp(KEY_ZERO_VANILLA_BUILDER_POOL, true);
        textureTickDefer = store.loadBoolWithSysProp(KEY_TEXTURE_TICK_DEFER, true);
        animatedSpriteOrder = store.loadBoolWithSysProp(KEY_ANIMATED_SPRITE_ORDER, true);
        animateOnlyVisible = store.loadBoolWithSysProp(KEY_ANIMATE_ONLY_VISIBLE, true);
        clientLightBudget = store.loadBoolWithSysProp(KEY_CLIENT_LIGHT_BUDGET, false);
        occlusionProfitGate = store.loadBoolWithSysProp(KEY_OCCLUSION_PROFIT_GATE, false);
        backgroundVertexCopy = store.loadBoolWithSysProp(KEY_BACKGROUND_VERTEX_COPY, true);
        recyclePollingSkip = store.loadBoolWithSysProp(KEY_RECYCLE_POLLING_SKIP, true);
        terrainRgss = store.loadBoolWithSysProp(KEY_TERRAIN_RGSS, false);
        terrainFadeIn = store.loadBoolWithSysProp(KEY_TERRAIN_FADE_IN, false);
        modCompatXaero = store.loadBoolWithSysProp(KEY_MOD_COMPAT_XAERO, true);
        modCompatSkinLayers = store.loadBoolWithSysProp(KEY_MOD_COMPAT_SKIN_LAYERS, true);
        modCompatScalableLux = store.loadBoolWithSysProp(KEY_MOD_COMPAT_SCALABLE_LUX, true);
        modCompatLambDynLights = store.loadBoolWithSysProp(KEY_MOD_COMPAT_LAMB_DYN_LIGHTS, true);
        modCompatParticleCore = store.loadBoolWithSysProp(KEY_MOD_COMPAT_PARTICLE_CORE, true);
        itemFrameLod = store.loadBoolWithSysProp(KEY_ITEM_FRAME_LOD, true);
        itemFrameLodDist = store.loadIntWithSysProp(KEY_ITEM_FRAME_LOD_DIST, 32, 8, 128);
        itemFrameBackfaceCull = store.loadBoolWithSysProp(KEY_ITEM_FRAME_BACKFACE_CULL, true);
        beaconFrustumCull = store.loadBoolWithSysProp(KEY_BEACON_FRUSTUM_CULL, true);
        endGatewayCull = store.loadBoolWithSysProp(KEY_END_GATEWAY_CULL, true);
        weatherFrustumCull = store.loadBoolWithSysProp(KEY_WEATHER_FRUSTUM_CULL, true);
        biomeBlendFast = store.loadBoolWithSysProp(KEY_BIOME_BLEND_FAST, true);
        biomeBlendOklab = store.loadBoolWithSysProp(KEY_BIOME_BLEND_OKLAB, true);
        biomeBlendRadius = store.loadIntWithSysProp(KEY_BIOME_BLEND_RADIUS, 0, 0, 14);
        disableSupersededMods = store.loadBoolWithSysProp(KEY_DISABLE_SUPERSEDED_MODS, true);
    }

    void initDefaults() {
        store.putDefault(KEY_DEFERRED_SKY, deferredSky);
        store.putDefault(KEY_FANCY_CLOUD_PREPASS, fancyCloudPrepass);
        store.putDefault(KEY_VIS_SET_LONG, visSetLong);
        store.putDefault(KEY_NEAREST_PLANE_QUAD_SORT, nearestPlaneQuadSort);
        store.putDefault(KEY_ZERO_VANILLA_BUILDER_POOL, zeroVanillaBuilderPool);
        store.putDefault(KEY_TEXTURE_TICK_DEFER, textureTickDefer);
        store.putDefault(KEY_ANIMATED_SPRITE_ORDER, animatedSpriteOrder);
        store.putDefault(KEY_ANIMATE_ONLY_VISIBLE, animateOnlyVisible);
        store.putDefault(KEY_CLIENT_LIGHT_BUDGET, clientLightBudget);
        store.putDefault(KEY_OCCLUSION_PROFIT_GATE, occlusionProfitGate);
        store.putDefault(KEY_BACKGROUND_VERTEX_COPY, backgroundVertexCopy);
        store.putDefault(KEY_RECYCLE_POLLING_SKIP, recyclePollingSkip);
        store.putDefault(KEY_TERRAIN_RGSS, terrainRgss);
        store.putDefault(KEY_TERRAIN_FADE_IN, terrainFadeIn);
        store.putDefault(KEY_MOD_COMPAT_XAERO, modCompatXaero);
        store.putDefault(KEY_MOD_COMPAT_SKIN_LAYERS, modCompatSkinLayers);
        store.putDefault(KEY_MOD_COMPAT_SCALABLE_LUX, modCompatScalableLux);
        store.putDefault(KEY_MOD_COMPAT_LAMB_DYN_LIGHTS, modCompatLambDynLights);
        store.putDefault(KEY_MOD_COMPAT_PARTICLE_CORE, modCompatParticleCore);
    }

    void applySysPropOverrides() {
        deferredSky = Dx12ConfigStore.loadBoolSysPropOverride(KEY_DEFERRED_SKY, deferredSky);
        fancyCloudPrepass = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FANCY_CLOUD_PREPASS, fancyCloudPrepass);
        visSetLong = Dx12ConfigStore.loadBoolSysPropOverride(KEY_VIS_SET_LONG, visSetLong);
        nearestPlaneQuadSort = Dx12ConfigStore.loadBoolSysPropOverride(KEY_NEAREST_PLANE_QUAD_SORT, nearestPlaneQuadSort);
        zeroVanillaBuilderPool = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ZERO_VANILLA_BUILDER_POOL, zeroVanillaBuilderPool);
        textureTickDefer = Dx12ConfigStore.loadBoolSysPropOverride(KEY_TEXTURE_TICK_DEFER, textureTickDefer);
        animatedSpriteOrder = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIMATED_SPRITE_ORDER, animatedSpriteOrder);
        animateOnlyVisible = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ANIMATE_ONLY_VISIBLE, animateOnlyVisible);
        clientLightBudget = Dx12ConfigStore.loadBoolSysPropOverride(KEY_CLIENT_LIGHT_BUDGET, clientLightBudget);
        occlusionProfitGate = Dx12ConfigStore.loadBoolSysPropOverride(KEY_OCCLUSION_PROFIT_GATE, occlusionProfitGate);
        backgroundVertexCopy = Dx12ConfigStore.loadBoolSysPropOverride(KEY_BACKGROUND_VERTEX_COPY, backgroundVertexCopy);
        recyclePollingSkip = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RECYCLE_POLLING_SKIP, recyclePollingSkip);
        terrainRgss = Dx12ConfigStore.loadBoolSysPropOverride(KEY_TERRAIN_RGSS, terrainRgss);
        terrainFadeIn = Dx12ConfigStore.loadBoolSysPropOverride(KEY_TERRAIN_FADE_IN, terrainFadeIn);
        modCompatXaero = Dx12ConfigStore.loadBoolSysPropOverride(KEY_MOD_COMPAT_XAERO, modCompatXaero);
        modCompatSkinLayers = Dx12ConfigStore.loadBoolSysPropOverride(KEY_MOD_COMPAT_SKIN_LAYERS, modCompatSkinLayers);
        modCompatScalableLux = Dx12ConfigStore.loadBoolSysPropOverride(KEY_MOD_COMPAT_SCALABLE_LUX, modCompatScalableLux);
        modCompatLambDynLights = Dx12ConfigStore.loadBoolSysPropOverride(KEY_MOD_COMPAT_LAMB_DYN_LIGHTS, modCompatLambDynLights);
        modCompatParticleCore = Dx12ConfigStore.loadBoolSysPropOverride(KEY_MOD_COMPAT_PARTICLE_CORE, modCompatParticleCore);
    }
}
