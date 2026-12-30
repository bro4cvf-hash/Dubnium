package com.xgdt.dx12.config;

import java.util.Map;

/**
 * Simple config manager for GL4DX12 mod using Java Properties.
 * Stores settings in {game_dir}/config/gl4dx12.properties
 */
public class Dx12Config {
    /** LOD 距离滑块的下限（区块）。 */
    public static final int LOD_DISTANCE_MIN = 32;
    /** LOD 距离滑块的上限（区块）；取该值表示「不限制」，即渲染到几何预算允许的最远处。 */
    public static final int LOD_DISTANCE_MAX = 1024;

    private static Dx12Config instance;
    private final Dx12ConfigStore store = new Dx12ConfigStore();
    private final Dx12ConfigDisplay display = new Dx12ConfigDisplay(store);
    private final Dx12ConfigLodAndRuntime lod = new Dx12ConfigLodAndRuntime(store);
    private final Dx12ConfigPerfA perfA = new Dx12ConfigPerfA(store);
    private final Dx12ConfigPerfB perfB = new Dx12ConfigPerfB(store);
    private final Dx12ConfigVisual visual = new Dx12ConfigVisual(store);

    private Dx12Config() { load(); }

    public static Dx12Config getInstance() {
        if (instance == null) { instance = new Dx12Config(); }
        return instance;
    }

    public int getAaMode() { return display.getAaMode(); }
    public void setAaMode(int mode) { display.setAaMode(mode); }
    public int getRenderScale() { return display.getRenderScale(); }
    public void setRenderScale(int scale) { display.setRenderScale(scale); }
    public int getUpscaleMode() { return display.getUpscaleMode(); }
    public void setUpscaleMode(int mode) { display.setUpscaleMode(mode); }
    public int getUpscaleSharpness() { return display.getUpscaleSharpness(); }
    public void setUpscaleSharpness(int sharpness) { display.setUpscaleSharpness(sharpness); }
    public int getFrameGen() { return display.getFrameGen(); }
    public void setFrameGen(int enabled) { display.setFrameGen(enabled); }
    public int getFrameGenFrames() { return display.getFrameGenFrames(); }
    public void setFrameGenFrames(int frames) { display.setFrameGenFrames(frames); }
    public int getFrameGenStrength() { return display.getFrameGenStrength(); }
    public void setFrameGenStrength(int strength) { display.setFrameGenStrength(strength); }
    public String getNgxAppId() { return display.getNgxAppId(); }
    public void setNgxAppId(String appId) { display.setNgxAppId(appId); }
    public int getDlssSr() { return display.getDlssSr(); }
    public void setDlssSr(int enabled) { display.setDlssSr(enabled); }
    public int getDlssQuality() { return display.getDlssQuality(); }
    public void setDlssQuality(int quality) { display.setDlssQuality(quality); }
    public int getDlssPreset() { return display.getDlssPreset(); }
    public void setDlssPreset(int preset) { display.setDlssPreset(preset); }
    public int getDlssFg() { return display.getDlssFg(); }
    public void setDlssFg(int enabled) { display.setDlssFg(enabled); }
    public int getDlssFgFrames() { return display.getDlssFgFrames(); }
    public void setDlssFgFrames(int frames) { display.setDlssFgFrames(frames); }
    public int getXessSr() { return display.getXessSr(); }
    public void setXessSr(int enabled) { display.setXessSr(enabled); }
    public int getXessQuality() { return display.getXessQuality(); }
    public void setXessQuality(int quality) { display.setXessQuality(quality); }
    public int getEffectiveRenderScale() { return display.getEffectiveRenderScale(); }
    public boolean isCustomFrameGenActive() { return display.isCustomFrameGenActive(); }
    public String getNgxProjectId() { return display.getNgxProjectId(); }
    public void setNgxProjectId(String projectId) { display.setNgxProjectId(projectId); }

    public int getLodEnabled() { return lod.getLodEnabled(); }
    public void setLodEnabled(int enabled) { lod.setLodEnabled(enabled); }
    public int getLodDistance() { return lod.getLodDistance(); }
    public void setLodDistance(int distance) { lod.setLodDistance(distance); }
    public int getLodQuality() { return lod.getLodQuality(); }
    public void setLodQuality(int quality) { lod.setLodQuality(quality); }
    public int getLodCache() { return lod.getLodCache(); }
    public void setLodCache(int enabled) { lod.setLodCache(enabled); }
    public int getProf() { return lod.getProf(); }
    public void setProf(int enabled) { lod.setProf(enabled); }
    public int getLodNearDetail() { return lod.getLodNearDetail(); }
    public void setLodNearDetail(int radius) { lod.setLodNearDetail(radius); }
    public int getHzb() { return lod.getHzb(); }
    public void setHzb(int enabled) { lod.setHzb(enabled); }
    public int getShowFps() { return lod.getShowFps(); }
    public boolean isShowFps() { return lod.isShowFps(); }
    public void setShowFps(int enabled) { lod.setShowFps(enabled); }
    public void setShowFps(boolean enabled) { lod.setShowFps(enabled ? 1 : 0); }
    public int getLodDebug() { return lod.getLodDebug(); }
    public void setLodDebug(int enabled) { lod.setLodDebug(enabled); }
    public boolean isLodActive() { return lod.isLodActive(); }
    public boolean isCullLeavesCrossSpecies() { return lod.isCullLeavesCrossSpecies(); }
    public void setCullLeavesCrossSpecies(boolean enabled) { lod.setCullLeavesCrossSpecies(enabled); }
    public boolean isCullMangroveRoots() { return lod.isCullMangroveRoots(); }
    public void setCullMangroveRoots(boolean enabled) { lod.setCullMangroveRoots(enabled); }
    public boolean isTuneVanillaThreadPriorities() { return lod.isTuneVanillaThreadPriorities(); }
    public void setTuneVanillaThreadPriorities(boolean enabled) { lod.setTuneVanillaThreadPriorities(enabled); }
    public boolean isStaticBeCache() { return lod.isStaticBeCache(); }
    public void setStaticBeCache(boolean enabled) { lod.setStaticBeCache(enabled); }
    public boolean isFastParticleExtract() { return lod.isFastParticleExtract(); }
    public void setFastParticleExtract(boolean enabled) { lod.setFastParticleExtract(enabled); }
    public boolean isGuiItemStampThrottle() { return lod.isGuiItemStampThrottle(); }
    public void setGuiItemStampThrottle(boolean enabled) { lod.setGuiItemStampThrottle(enabled); }
    public int getReflexMode() { return lod.getReflexMode(); }
    public void setReflexMode(int mode) { lod.setReflexMode(mode); }
    public int getReflexBackend() { return lod.getReflexBackend(); }
    public void setReflexBackend(int backend) { lod.setReflexBackend(backend); }
    public int getReflexOffsetUs() { return lod.getReflexOffsetUs(); }
    public void setReflexOffsetUs(int offsetUs) { lod.setReflexOffsetUs(offsetUs); }

    public boolean isGuiItemGlintSplit() { return perfA.isGuiItemGlintSplit(); }
    public void setGuiItemGlintSplit(boolean enabled) { perfA.setGuiItemGlintSplit(enabled); }
    public boolean isTextEffectMerge() { return perfA.isTextEffectMerge(); }
    public void setTextEffectMerge(boolean enabled) { perfA.setTextEffectMerge(enabled); }
    public boolean isDebugChartMerge() { return perfA.isDebugChartMerge(); }
    public void setDebugChartMerge(boolean enabled) { perfA.setDebugChartMerge(enabled); }
    public boolean isFontAntiThrash() { return perfA.isFontAntiThrash(); }
    public void setFontAntiThrash(boolean enabled) { perfA.setFontAntiThrash(enabled); }
    public boolean isEntityRendererCache() { return perfA.isEntityRendererCache(); }
    public void setEntityRendererCache(boolean enabled) { perfA.setEntityRendererCache(enabled); }
    public boolean isBeLightCache() { return perfA.isBeLightCache(); }
    public void setBeLightCache(boolean enabled) { perfA.setBeLightCache(enabled); }
    public boolean isEntityShadowCache() { return perfA.isEntityShadowCache(); }
    public void setEntityShadowCache(boolean enabled) { perfA.setEntityShadowCache(enabled); }
    public boolean isCullBoxMemo() { return perfA.isCullBoxMemo(); }
    public void setCullBoxMemo(boolean enabled) { perfA.setCullBoxMemo(enabled); }
    public boolean isEntityStateReuse() { return perfA.isEntityStateReuse(); }
    public void setEntityStateReuse(boolean enabled) { perfA.setEntityStateReuse(enabled); }
    public boolean isSubmitPosePool() { return perfA.isSubmitPosePool(); }
    public void setSubmitPosePool(boolean enabled) { perfA.setSubmitPosePool(enabled); }
    public boolean isIdleBeTicks() { return perfA.isIdleBeTicks(); }
    public void setIdleBeTicks(boolean enabled) { perfA.setIdleBeTicks(enabled); }
    public boolean isOutlineScissor() { return perfA.isOutlineScissor(); }
    public void setOutlineScissor(boolean enabled) { perfA.setOutlineScissor(enabled); }
    public boolean isSpriteMipRelease() { return perfA.isSpriteMipRelease(); }
    public void setSpriteMipRelease(boolean enabled) { perfA.setSpriteMipRelease(enabled); }
    public boolean isBlockStateCacheBatch() { return perfA.isBlockStateCacheBatch(); }
    public void setBlockStateCacheBatch(boolean enabled) { perfA.setBlockStateCacheBatch(enabled); }
    public boolean isZipPackIndex() { return perfA.isZipPackIndex(); }
    public void setZipPackIndex(boolean enabled) { perfA.setZipPackIndex(enabled); }
    public boolean isVectorInterner() { return perfA.isVectorInterner(); }
    public void setVectorInterner(boolean enabled) { perfA.setVectorInterner(enabled); }
    public boolean isEnclosedFluidCull() { return perfA.isEnclosedFluidCull(); }
    public void setEnclosedFluidCull(boolean enabled) { perfA.setEnclosedFluidCull(enabled); }
    public boolean isPaneCapCull() { return perfA.isPaneCapCull(); }
    public void setPaneCapCull(boolean enabled) { perfA.setPaneCapCull(enabled); }
    public boolean isFullCubeShapeCanon() { return perfA.isFullCubeShapeCanon(); }
    public void setFullCubeShapeCanon(boolean enabled) { perfA.setFullCubeShapeCanon(enabled); }
    public boolean isCubeModelSharedVerts() { return perfA.isCubeModelSharedVerts(); }
    public void setCubeModelSharedVerts(boolean enabled) { perfA.setCubeModelSharedVerts(enabled); }
    public boolean isWeatherFarPlaneCap() { return perfA.isWeatherFarPlaneCap(); }
    public void setWeatherFarPlaneCap(boolean enabled) { perfA.setWeatherFarPlaneCap(enabled); }
    public boolean isBufferGeometricGrowth() { return perfA.isBufferGeometricGrowth(); }
    public void setBufferGeometricGrowth(boolean enabled) { perfA.setBufferGeometricGrowth(enabled); }
    public boolean isOpaqueBatchPipelineSort() { return perfA.isOpaqueBatchPipelineSort(); }
    public void setOpaqueBatchPipelineSort(boolean enabled) { perfA.setOpaqueBatchPipelineSort(enabled); }
    public boolean isRenderTypeHashLookup() { return perfA.isRenderTypeHashLookup(); }
    public void setRenderTypeHashLookup(boolean enabled) { perfA.setRenderTypeHashLookup(enabled); }
    public boolean isParticleCornerCache() { return perfA.isParticleCornerCache(); }
    public void setParticleCornerCache(boolean enabled) { perfA.setParticleCornerCache(enabled); }
    public boolean isParticleLightCache() { return perfA.isParticleLightCache(); }
    public void setParticleLightCache(boolean enabled) { perfA.setParticleLightCache(enabled); }
    public boolean isParticleAirCollision() { return perfA.isParticleAirCollision(); }
    public void setParticleAirCollision(boolean enabled) { perfA.setParticleAirCollision(enabled); }
    public boolean isParticleParallelExtract() { return perfA.isParticleParallelExtract(); }
    public void setParticleParallelExtract(boolean enabled) { perfA.setParticleParallelExtract(enabled); }

    public boolean isDeferredSky() { return perfB.isDeferredSky(); }
    public void setDeferredSky(boolean enabled) { perfB.setDeferredSky(enabled); }
    public boolean isFancyCloudPrepass() { return perfB.isFancyCloudPrepass(); }
    public void setFancyCloudPrepass(boolean enabled) { perfB.setFancyCloudPrepass(enabled); }
    public boolean isVisSetLong() { return perfB.isVisSetLong(); }
    public void setVisSetLong(boolean enabled) { perfB.setVisSetLong(enabled); }
    public boolean isNearestPlaneQuadSort() { return perfB.isNearestPlaneQuadSort(); }
    public void setNearestPlaneQuadSort(boolean enabled) { perfB.setNearestPlaneQuadSort(enabled); }
    public boolean isZeroVanillaBuilderPool() { return perfB.isZeroVanillaBuilderPool(); }
    public void setZeroVanillaBuilderPool(boolean enabled) { perfB.setZeroVanillaBuilderPool(enabled); }
    public boolean isTextureTickDefer() { return perfB.isTextureTickDefer(); }
    public void setTextureTickDefer(boolean enabled) { perfB.setTextureTickDefer(enabled); }
    public boolean isAnimatedSpriteOrder() { return perfB.isAnimatedSpriteOrder(); }
    public void setAnimatedSpriteOrder(boolean enabled) { perfB.setAnimatedSpriteOrder(enabled); }
    public boolean isAnimateOnlyVisible() { return perfB.isAnimateOnlyVisible(); }
    public void setAnimateOnlyVisible(boolean enabled) { perfB.setAnimateOnlyVisible(enabled); }
    public boolean isClientLightBudget() { return perfB.isClientLightBudget(); }
    public void setClientLightBudget(boolean enabled) { perfB.setClientLightBudget(enabled); }
    public boolean isOcclusionProfitGate() { return perfB.isOcclusionProfitGate(); }
    public void setOcclusionProfitGate(boolean enabled) { perfB.setOcclusionProfitGate(enabled); }
    public boolean isBackgroundVertexCopy() { return perfB.isBackgroundVertexCopy(); }
    public void setBackgroundVertexCopy(boolean enabled) { perfB.setBackgroundVertexCopy(enabled); }
    public boolean isRecyclePollingSkip() { return perfB.isRecyclePollingSkip(); }
    public void setRecyclePollingSkip(boolean enabled) { perfB.setRecyclePollingSkip(enabled); }
    public boolean isTerrainRgss() { return perfB.isTerrainRgss(); }
    public void setTerrainRgss(boolean enabled) { perfB.setTerrainRgss(enabled); }
    public boolean isTerrainFadeIn() { return perfB.isTerrainFadeIn(); }
    public void setTerrainFadeIn(boolean enabled) { perfB.setTerrainFadeIn(enabled); }
    public boolean isModCompatXaero() { return perfB.isModCompatXaero(); }
    public void setModCompatXaero(boolean enabled) { perfB.setModCompatXaero(enabled); }
    public boolean isModCompatSkinLayers() { return perfB.isModCompatSkinLayers(); }
    public void setModCompatSkinLayers(boolean enabled) { perfB.setModCompatSkinLayers(enabled); }
    public boolean isModCompatScalableLux() { return perfB.isModCompatScalableLux(); }
    public void setModCompatScalableLux(boolean enabled) { perfB.setModCompatScalableLux(enabled); }
    public boolean isModCompatLambDynLights() { return perfB.isModCompatLambDynLights(); }
    public void setModCompatLambDynLights(boolean enabled) { perfB.setModCompatLambDynLights(enabled); }
    public boolean isModCompatParticleCore() { return perfB.isModCompatParticleCore(); }
    public void setModCompatParticleCore(boolean enabled) { perfB.setModCompatParticleCore(enabled); }
    public boolean isItemFrameLod() { return perfB.isItemFrameLod(); }
    public void setItemFrameLod(boolean enabled) { perfB.setItemFrameLod(enabled); }
    public int getItemFrameLodDist() { return perfB.getItemFrameLodDist(); }
    public void setItemFrameLodDist(int dist) { perfB.setItemFrameLodDist(dist); }
    public boolean isItemFrameBackfaceCull() { return perfB.isItemFrameBackfaceCull(); }
    public void setItemFrameBackfaceCull(boolean enabled) { perfB.setItemFrameBackfaceCull(enabled); }
    public boolean isBeaconFrustumCull() { return perfB.isBeaconFrustumCull(); }
    public void setBeaconFrustumCull(boolean enabled) { perfB.setBeaconFrustumCull(enabled); }
    public boolean isEndGatewayCull() { return perfB.isEndGatewayCull(); }
    public void setEndGatewayCull(boolean enabled) { perfB.setEndGatewayCull(enabled); }
    public boolean isWeatherFrustumCull() { return perfB.isWeatherFrustumCull(); }
    public void setWeatherFrustumCull(boolean enabled) { perfB.setWeatherFrustumCull(enabled); }
    public boolean isBiomeBlendFast() { return perfB.isBiomeBlendFast(); }
    public void setBiomeBlendFast(boolean enabled) { perfB.setBiomeBlendFast(enabled); }
    public boolean isBiomeBlendOklab() { return perfB.isBiomeBlendOklab(); }
    public void setBiomeBlendOklab(boolean enabled) { perfB.setBiomeBlendOklab(enabled); }
    public int getBiomeBlendRadius() { return perfB.getBiomeBlendRadius(); }
    public void setBiomeBlendRadius(int radius) { perfB.setBiomeBlendRadius(radius); }
    public boolean isDisableSupersededMods() { return perfB.isDisableSupersededMods(); }
    public void setDisableSupersededMods(boolean enabled) { perfB.setDisableSupersededMods(enabled); }

    public boolean isAnimWaterStill() { return visual.isAnimWaterStill(); }
    public void setAnimWaterStill(boolean enabled) { visual.setAnimWaterStill(enabled); }
    public boolean isAnimWaterFlow() { return visual.isAnimWaterFlow(); }
    public void setAnimWaterFlow(boolean enabled) { visual.setAnimWaterFlow(enabled); }
    public boolean isAnimLavaStill() { return visual.isAnimLavaStill(); }
    public void setAnimLavaStill(boolean enabled) { visual.setAnimLavaStill(enabled); }
    public boolean isAnimLavaFlow() { return visual.isAnimLavaFlow(); }
    public void setAnimLavaFlow(boolean enabled) { visual.setAnimLavaFlow(enabled); }
    public boolean isAnimFire() { return visual.isAnimFire(); }
    public void setAnimFire(boolean enabled) { visual.setAnimFire(enabled); }
    public boolean isAnimPortal() { return visual.isAnimPortal(); }
    public void setAnimPortal(boolean enabled) { visual.setAnimPortal(enabled); }
    public boolean isAnimSculk() { return visual.isAnimSculk(); }
    public void setAnimSculk(boolean enabled) { visual.setAnimSculk(enabled); }
    public boolean isAnimBlocksMaster() { return visual.isAnimBlocksMaster(); }
    public void setAnimBlocksMaster(boolean enabled) { visual.setAnimBlocksMaster(enabled); }
    public boolean isParticlesMaster() { return visual.isParticlesMaster(); }
    public void setParticlesMaster(boolean enabled) { visual.setParticlesMaster(enabled); }
    public boolean isParticleBlockBreak() { return visual.isParticleBlockBreak(); }
    public void setParticleBlockBreak(boolean enabled) { visual.setParticleBlockBreak(enabled); }
    public boolean isParticleBlockBreaking() { return visual.isParticleBlockBreaking(); }
    public void setParticleBlockBreaking(boolean enabled) { visual.setParticleBlockBreaking(enabled); }
    public boolean isParticleRainSplash() { return visual.isParticleRainSplash(); }
    public void setParticleRainSplash(boolean enabled) { visual.setParticleRainSplash(enabled); }
    public boolean isFogMaster() { return visual.isFogMaster(); }
    public void setFogMaster(boolean enabled) { visual.setFogMaster(enabled); }
    public boolean isFogOverworld() { return visual.isFogOverworld(); }
    public void setFogOverworld(boolean enabled) { visual.setFogOverworld(enabled); }
    public boolean isFogNether() { return visual.isFogNether(); }
    public void setFogNether(boolean enabled) { visual.setFogNether(enabled); }
    public boolean isFogEnd() { return visual.isFogEnd(); }
    public void setFogEnd(boolean enabled) { visual.setFogEnd(enabled); }
    public boolean isFogWater() { return visual.isFogWater(); }
    public void setFogWater(boolean enabled) { visual.setFogWater(enabled); }
    public boolean isFogLava() { return visual.isFogLava(); }
    public void setFogLava(boolean enabled) { visual.setFogLava(enabled); }
    public boolean isFogPowderSnow() { return visual.isFogPowderSnow(); }
    public void setFogPowderSnow(boolean enabled) { visual.setFogPowderSnow(enabled); }
    public boolean isRenderItemFrame() { return visual.isRenderItemFrame(); }
    public void setRenderItemFrame(boolean enabled) { visual.setRenderItemFrame(enabled); }
    public boolean isRenderArmorStand() { return visual.isRenderArmorStand(); }
    public void setRenderArmorStand(boolean enabled) { visual.setRenderArmorStand(enabled); }
    public boolean isRenderPainting() { return visual.isRenderPainting(); }
    public void setRenderPainting(boolean enabled) { visual.setRenderPainting(enabled); }
    public boolean isRenderPiston() { return visual.isRenderPiston(); }
    public void setRenderPiston(boolean enabled) { visual.setRenderPiston(enabled); }
    public boolean isRenderBeaconBeam() { return visual.isRenderBeaconBeam(); }
    public void setRenderBeaconBeam(boolean enabled) { visual.setRenderBeaconBeam(enabled); }
    public int getBeaconBeamMaxHeight() { return visual.getBeaconBeamMaxHeight(); }
    public void setBeaconBeamMaxHeight(int height) { visual.setBeaconBeamMaxHeight(height); }
    public boolean isRenderPlayerNameTag() { return visual.isRenderPlayerNameTag(); }
    public void setRenderPlayerNameTag(boolean enabled) { visual.setRenderPlayerNameTag(enabled); }
    public boolean isRenderArmorStandNameTag() { return visual.isRenderArmorStandNameTag(); }
    public void setRenderArmorStandNameTag(boolean enabled) { visual.setRenderArmorStandNameTag(enabled); }
    public boolean isRenderItemFrameNameTag() { return visual.isRenderItemFrameNameTag(); }
    public void setRenderItemFrameNameTag(boolean enabled) { visual.setRenderItemFrameNameTag(enabled); }
    public boolean isSkySun() { return visual.isSkySun(); }
    public void setSkySun(boolean enabled) { visual.setSkySun(enabled); }
    public boolean isSkyMoon() { return visual.isSkyMoon(); }
    public void setSkyMoon(boolean enabled) { visual.setSkyMoon(enabled); }
    public boolean isSkyStars() { return visual.isSkyStars(); }
    public void setSkyStars(boolean enabled) { visual.setSkyStars(enabled); }
    public boolean isSkyGradient() { return visual.isSkyGradient(); }
    public void setSkyGradient(boolean enabled) { visual.setSkyGradient(enabled); }
    public boolean isRenderRainSnow() { return visual.isRenderRainSnow(); }
    public void setRenderRainSnow(boolean enabled) { visual.setRenderRainSnow(enabled); }
    public boolean isBiomeColors() { return visual.isBiomeColors(); }
    public void setBiomeColors(boolean enabled) { visual.setBiomeColors(enabled); }
    public boolean isInstantSneak() { return visual.isInstantSneak(); }
    public void setInstantSneak(boolean enabled) { visual.setInstantSneak(enabled); }
    public boolean isPreventPostShaders() { return visual.isPreventPostShaders(); }
    public void setPreventPostShaders(boolean enabled) { visual.setPreventPostShaders(enabled); }

    private void load() {
        try {
            if (store.exists()) {
                store.loadFromFile();
                display.loadFromProps();
                lod.loadFromProps();
                perfA.loadFromProps();
                perfB.loadFromProps();
                visual.loadFromProps();
                lod.syncProfOverlay();
                lod.syncFpsOverlay();
                Dx12ConfigStore.LOGGER.info(
                    "[dx12-wm] Config loaded: aa_mode={} render_scale={} upscale_mode={} frame_gen={} frame_gen_frames={} ngx={} dlss_sr={} dlss_quality={} dlss_fg={} dlss_fg_frames={} xess_sr={} xess_quality={} lod={} lod_distance={} lod_quality={} lod_cache={} hzb={}",
                    display.getAaMode(), display.getRenderScale(), display.getUpscaleMode(),
                    display.getFrameGen(), display.getFrameGenFrames(),
                    display.getNgxAppId().isEmpty() && display.getNgxProjectId().isEmpty() ? "builtin" : "configured",
                    display.getDlssSr(), display.getDlssQuality(), display.getDlssFg(), display.getDlssFgFrames(),
                    display.getXessSr(), display.getXessQuality(),
                    lod.getLodEnabled(), lod.getLodDistance(), lod.getLodQuality(), lod.getLodCache(), lod.getHzb());
                Dx12ConfigStore.LOGGER.info("[dx12-wm] LOD 近圈精度半径={} 方块", lod.getLodNearDetail());
            } else {
                Dx12ConfigStore.LOGGER.info("[dx12-wm] No config file found, using defaults");
                display.initDefaults();
                lod.initDefaults();
                perfA.initDefaults();
                perfB.initDefaults();
                visual.initDefaults();
                lod.applySysPropOverrides();
                perfA.applySysPropOverrides();
                perfB.applySysPropOverrides();
                visual.applySysPropOverrides();
                lod.syncFpsOverlay();
                store.save();
            }
        } catch (Exception e) {
            Dx12ConfigStore.LOGGER.warn("[dx12-wm] Failed to load config: {}", e.getMessage());
        }
    }

    public Map<String, String> snapshotProperties() { return store.snapshotProperties(); }

    public boolean setRawProperty(String key, String value, boolean save) {
        if (key == null || key.isBlank()) { return false; }
        String k = key.trim();
        store.setRaw(k, value);
        if (Dx12ConfigLodAndRuntime.KEY_PROF.equals(k)) { lod.setProfRaw(value); }
        else if (Dx12ConfigLodAndRuntime.KEY_SHOW_FPS.equals(k)) { lod.setShowFpsRaw(value); }
        if (save) { store.save(); }
        return true;
    }
}
