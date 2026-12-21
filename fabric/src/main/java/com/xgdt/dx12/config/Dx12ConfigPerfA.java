package com.xgdt.dx12.config;

/**
 * Wave 0A: Perf / Engine toggles (part A: GUI, entity, cache, culling, particle extraction).
 */
final class Dx12ConfigPerfA {
    private static final String KEY_GUI_ITEM_GLINT_SPLIT = "guiItemGlintSplit";
    private static final String KEY_TEXT_EFFECT_MERGE = "textEffectMerge";
    private static final String KEY_DEBUG_CHART_MERGE = "debugChartMerge";
    private static final String KEY_FONT_ANTI_THRASH = "fontAntiThrash";
    private static final String KEY_ENTITY_RENDERER_CACHE = "entityRendererCache";
    private static final String KEY_BE_LIGHT_CACHE = "beLightCache";
    private static final String KEY_ENTITY_SHADOW_CACHE = "entityShadowCache";
    private static final String KEY_CULL_BOX_MEMO = "cullBoxMemo";
    private static final String KEY_ENTITY_STATE_REUSE = "entityStateReuse";
    private static final String KEY_SUBMIT_POSE_POOL = "submitPosePool";
    private static final String KEY_IDLE_BE_TICKS = "idleBeTicks";
    private static final String KEY_OUTLINE_SCISSOR = "outlineScissor";
    private static final String KEY_SPRITE_MIP_RELEASE = "spriteMipRelease";
    private static final String KEY_BLOCK_STATE_CACHE_BATCH = "blockStateCacheBatch";
    private static final String KEY_ZIP_PACK_INDEX = "zipPackIndex";
    private static final String KEY_VECTOR_INTERNER = "vectorInterner";
    private static final String KEY_ENCLOSED_FLUID_CULL = "enclosedFluidCull";
    private static final String KEY_PANE_CAP_CULL = "paneCapCull";
    private static final String KEY_FULL_CUBE_SHAPE_CANON = "fullCubeShapeCanon";
    private static final String KEY_CUBE_MODEL_SHARED_VERTS = "cubeModelSharedVerts";
    private static final String KEY_WEATHER_FAR_PLANE_CAP = "weatherFarPlaneCap";
    private static final String KEY_BUFFER_GEOMETRIC_GROWTH = "bufferGeometricGrowth";
    private static final String KEY_OPAQUE_BATCH_PIPELINE_SORT = "opaqueBatchPipelineSort";
    private static final String KEY_RENDER_TYPE_HASH_LOOKUP = "renderTypeHashLookup";
    private static final String KEY_PARTICLE_CORNER_CACHE = "particleCornerCache";
    private static final String KEY_PARTICLE_LIGHT_CACHE = "particleLightCache";
    private static final String KEY_PARTICLE_AIR_COLLISION = "particleAirCollision";
    private static final String KEY_PARTICLE_PARALLEL_EXTRACT = "particleParallelExtract";

    private final Dx12ConfigStore store;

    private volatile boolean guiItemGlintSplit = true;
    private volatile boolean textEffectMerge = true;
    private volatile boolean debugChartMerge = true;
    private volatile boolean fontAntiThrash = true;
    private volatile boolean entityRendererCache = true;
    private volatile boolean beLightCache = true;
    private volatile boolean entityShadowCache = true;
    private volatile boolean cullBoxMemo = true;
    private volatile boolean entityStateReuse = true;
    private volatile boolean submitPosePool = true;
    private volatile boolean idleBeTicks = true;
    private volatile boolean outlineScissor = true;
    private volatile boolean spriteMipRelease = true;
    private volatile boolean blockStateCacheBatch = true;
    private volatile boolean zipPackIndex = true;
    private volatile boolean vectorInterner = true;
    private volatile boolean enclosedFluidCull = true;
    private volatile boolean paneCapCull = true;
    private volatile boolean fullCubeShapeCanon = true;
    private volatile boolean cubeModelSharedVerts = true;
    private volatile boolean weatherFarPlaneCap = true;
    private volatile boolean bufferGeometricGrowth = true;
    private volatile boolean opaqueBatchPipelineSort = true;
    private volatile boolean renderTypeHashLookup = true;
    private volatile boolean particleCornerCache = true;
    private volatile boolean particleLightCache = true;
    private volatile boolean particleAirCollision = true;
    private volatile boolean particleParallelExtract = true;

    Dx12ConfigPerfA(Dx12ConfigStore store) {
        this.store = store;
    }

    boolean isGuiItemGlintSplit() { return guiItemGlintSplit; }
    void setGuiItemGlintSplit(boolean v) { guiItemGlintSplit = v; store.setBool(KEY_GUI_ITEM_GLINT_SPLIT, v); }
    boolean isTextEffectMerge() { return textEffectMerge; }
    void setTextEffectMerge(boolean v) { textEffectMerge = v; store.setBool(KEY_TEXT_EFFECT_MERGE, v); }
    boolean isDebugChartMerge() { return debugChartMerge; }
    void setDebugChartMerge(boolean v) { debugChartMerge = v; store.setBool(KEY_DEBUG_CHART_MERGE, v); }
    boolean isFontAntiThrash() { return fontAntiThrash; }
    void setFontAntiThrash(boolean v) { fontAntiThrash = v; store.setBool(KEY_FONT_ANTI_THRASH, v); }
    boolean isEntityRendererCache() { return entityRendererCache; }
    void setEntityRendererCache(boolean v) { entityRendererCache = v; store.setBool(KEY_ENTITY_RENDERER_CACHE, v); }
    boolean isBeLightCache() { return beLightCache; }
    void setBeLightCache(boolean v) { beLightCache = v; store.setBool(KEY_BE_LIGHT_CACHE, v); }
    boolean isEntityShadowCache() { return entityShadowCache; }
    void setEntityShadowCache(boolean v) { entityShadowCache = v; store.setBool(KEY_ENTITY_SHADOW_CACHE, v); }
    boolean isCullBoxMemo() { return cullBoxMemo; }
    void setCullBoxMemo(boolean v) { cullBoxMemo = v; store.setBool(KEY_CULL_BOX_MEMO, v); }
    boolean isEntityStateReuse() { return entityStateReuse; }
    void setEntityStateReuse(boolean v) { entityStateReuse = v; store.setBool(KEY_ENTITY_STATE_REUSE, v); }
    boolean isSubmitPosePool() { return submitPosePool; }
    void setSubmitPosePool(boolean v) { submitPosePool = v; store.setBool(KEY_SUBMIT_POSE_POOL, v); }
    boolean isIdleBeTicks() { return idleBeTicks; }
    void setIdleBeTicks(boolean v) { idleBeTicks = v; store.setBool(KEY_IDLE_BE_TICKS, v); }
    boolean isOutlineScissor() { return outlineScissor; }
    void setOutlineScissor(boolean v) { outlineScissor = v; store.setBool(KEY_OUTLINE_SCISSOR, v); }
    boolean isSpriteMipRelease() { return spriteMipRelease; }
    void setSpriteMipRelease(boolean v) { spriteMipRelease = v; store.setBool(KEY_SPRITE_MIP_RELEASE, v); }
    boolean isBlockStateCacheBatch() { return blockStateCacheBatch; }
    void setBlockStateCacheBatch(boolean v) { blockStateCacheBatch = v; store.setBool(KEY_BLOCK_STATE_CACHE_BATCH, v); }
    boolean isZipPackIndex() { return zipPackIndex; }
    void setZipPackIndex(boolean v) { zipPackIndex = v; store.setBool(KEY_ZIP_PACK_INDEX, v); }
    boolean isVectorInterner() { return vectorInterner; }
    void setVectorInterner(boolean v) { vectorInterner = v; store.setBool(KEY_VECTOR_INTERNER, v); }
    boolean isEnclosedFluidCull() { return enclosedFluidCull; }
    void setEnclosedFluidCull(boolean v) { enclosedFluidCull = v; store.setBool(KEY_ENCLOSED_FLUID_CULL, v); }
    boolean isPaneCapCull() { return paneCapCull; }
    void setPaneCapCull(boolean v) { paneCapCull = v; store.setBool(KEY_PANE_CAP_CULL, v); }
    boolean isFullCubeShapeCanon() { return fullCubeShapeCanon; }
    void setFullCubeShapeCanon(boolean v) { fullCubeShapeCanon = v; store.setBool(KEY_FULL_CUBE_SHAPE_CANON, v); }
    boolean isCubeModelSharedVerts() { return cubeModelSharedVerts; }
    void setCubeModelSharedVerts(boolean v) { cubeModelSharedVerts = v; store.setBool(KEY_CUBE_MODEL_SHARED_VERTS, v); }
    boolean isWeatherFarPlaneCap() { return weatherFarPlaneCap; }
    void setWeatherFarPlaneCap(boolean v) { weatherFarPlaneCap = v; store.setBool(KEY_WEATHER_FAR_PLANE_CAP, v); }
    boolean isBufferGeometricGrowth() { return bufferGeometricGrowth; }
    void setBufferGeometricGrowth(boolean v) { bufferGeometricGrowth = v; store.setBool(KEY_BUFFER_GEOMETRIC_GROWTH, v); }
    boolean isOpaqueBatchPipelineSort() { return opaqueBatchPipelineSort; }
    void setOpaqueBatchPipelineSort(boolean v) { opaqueBatchPipelineSort = v; store.setBool(KEY_OPAQUE_BATCH_PIPELINE_SORT, v); }
    boolean isRenderTypeHashLookup() { return renderTypeHashLookup; }
    void setRenderTypeHashLookup(boolean v) { renderTypeHashLookup = v; store.setBool(KEY_RENDER_TYPE_HASH_LOOKUP, v); }
    boolean isParticleCornerCache() { return particleCornerCache; }
    void setParticleCornerCache(boolean v) { particleCornerCache = v; store.setBool(KEY_PARTICLE_CORNER_CACHE, v); }
    boolean isParticleLightCache() { return particleLightCache; }
    void setParticleLightCache(boolean v) { particleLightCache = v; store.setBool(KEY_PARTICLE_LIGHT_CACHE, v); }
    boolean isParticleAirCollision() { return particleAirCollision; }
    void setParticleAirCollision(boolean v) { particleAirCollision = v; store.setBool(KEY_PARTICLE_AIR_COLLISION, v); }
    boolean isParticleParallelExtract() { return particleParallelExtract; }
    void setParticleParallelExtract(boolean v) { particleParallelExtract = v; store.setBool(KEY_PARTICLE_PARALLEL_EXTRACT, v); }

    void loadFromProps() {
        guiItemGlintSplit = store.loadBoolWithSysProp(KEY_GUI_ITEM_GLINT_SPLIT, true);
        textEffectMerge = store.loadBoolWithSysProp(KEY_TEXT_EFFECT_MERGE, true);
        debugChartMerge = store.loadBoolWithSysProp(KEY_DEBUG_CHART_MERGE, true);
        fontAntiThrash = store.loadBoolWithSysProp(KEY_FONT_ANTI_THRASH, true);
        entityRendererCache = store.loadBoolWithSysProp(KEY_ENTITY_RENDERER_CACHE, true);
        beLightCache = store.loadBoolWithSysProp(KEY_BE_LIGHT_CACHE, true);
        entityShadowCache = store.loadBoolWithSysProp(KEY_ENTITY_SHADOW_CACHE, true);
        cullBoxMemo = store.loadBoolWithSysProp(KEY_CULL_BOX_MEMO, true);
        entityStateReuse = store.loadBoolWithSysProp(KEY_ENTITY_STATE_REUSE, true);
        submitPosePool = store.loadBoolWithSysProp(KEY_SUBMIT_POSE_POOL, true);
        idleBeTicks = store.loadBoolWithSysProp(KEY_IDLE_BE_TICKS, true);
        outlineScissor = store.loadBoolWithSysProp(KEY_OUTLINE_SCISSOR, true);
        spriteMipRelease = store.loadBoolWithSysProp(KEY_SPRITE_MIP_RELEASE, true);
        blockStateCacheBatch = store.loadBoolWithSysProp(KEY_BLOCK_STATE_CACHE_BATCH, true);
        zipPackIndex = store.loadBoolWithSysProp(KEY_ZIP_PACK_INDEX, true);
        vectorInterner = store.loadBoolWithSysProp(KEY_VECTOR_INTERNER, true);
        enclosedFluidCull = store.loadBoolWithSysProp(KEY_ENCLOSED_FLUID_CULL, true);
        paneCapCull = store.loadBoolWithSysProp(KEY_PANE_CAP_CULL, true);
        fullCubeShapeCanon = store.loadBoolWithSysProp(KEY_FULL_CUBE_SHAPE_CANON, true);
        cubeModelSharedVerts = store.loadBoolWithSysProp(KEY_CUBE_MODEL_SHARED_VERTS, true);
        weatherFarPlaneCap = store.loadBoolWithSysProp(KEY_WEATHER_FAR_PLANE_CAP, true);
        bufferGeometricGrowth = store.loadBoolWithSysProp(KEY_BUFFER_GEOMETRIC_GROWTH, true);
        opaqueBatchPipelineSort = store.loadBoolWithSysProp(KEY_OPAQUE_BATCH_PIPELINE_SORT, true);
        renderTypeHashLookup = store.loadBoolWithSysProp(KEY_RENDER_TYPE_HASH_LOOKUP, true);
        particleCornerCache = store.loadBoolWithSysProp(KEY_PARTICLE_CORNER_CACHE, true);
        particleLightCache = store.loadBoolWithSysProp(KEY_PARTICLE_LIGHT_CACHE, true);
        particleAirCollision = store.loadBoolWithSysProp(KEY_PARTICLE_AIR_COLLISION, true);
        particleParallelExtract = store.loadBoolWithSysProp(KEY_PARTICLE_PARALLEL_EXTRACT, true);
    }

    void initDefaults() {
        store.putDefault(KEY_GUI_ITEM_GLINT_SPLIT, guiItemGlintSplit);
        store.putDefault(KEY_TEXT_EFFECT_MERGE, textEffectMerge);
        store.putDefault(KEY_DEBUG_CHART_MERGE, debugChartMerge);
        store.putDefault(KEY_FONT_ANTI_THRASH, fontAntiThrash);
        store.putDefault(KEY_ENTITY_RENDERER_CACHE, entityRendererCache);
        store.putDefault(KEY_BE_LIGHT_CACHE, beLightCache);
        store.putDefault(KEY_ENTITY_SHADOW_CACHE, entityShadowCache);
        store.putDefault(KEY_CULL_BOX_MEMO, cullBoxMemo);
        store.putDefault(KEY_ENTITY_STATE_REUSE, entityStateReuse);
        store.putDefault(KEY_SUBMIT_POSE_POOL, submitPosePool);
        store.putDefault(KEY_IDLE_BE_TICKS, idleBeTicks);
        store.putDefault(KEY_OUTLINE_SCISSOR, outlineScissor);
        store.putDefault(KEY_SPRITE_MIP_RELEASE, spriteMipRelease);
        store.putDefault(KEY_BLOCK_STATE_CACHE_BATCH, blockStateCacheBatch);
        store.putDefault(KEY_ZIP_PACK_INDEX, zipPackIndex);
        store.putDefault(KEY_VECTOR_INTERNER, vectorInterner);
        store.putDefault(KEY_ENCLOSED_FLUID_CULL, enclosedFluidCull);
        store.putDefault(KEY_PANE_CAP_CULL, paneCapCull);
        store.putDefault(KEY_FULL_CUBE_SHAPE_CANON, fullCubeShapeCanon);
        store.putDefault(KEY_CUBE_MODEL_SHARED_VERTS, cubeModelSharedVerts);
        store.putDefault(KEY_WEATHER_FAR_PLANE_CAP, weatherFarPlaneCap);
        store.putDefault(KEY_BUFFER_GEOMETRIC_GROWTH, bufferGeometricGrowth);
        store.putDefault(KEY_OPAQUE_BATCH_PIPELINE_SORT, opaqueBatchPipelineSort);
        store.putDefault(KEY_RENDER_TYPE_HASH_LOOKUP, renderTypeHashLookup);
        store.putDefault(KEY_PARTICLE_CORNER_CACHE, particleCornerCache);
        store.putDefault(KEY_PARTICLE_LIGHT_CACHE, particleLightCache);
        store.putDefault(KEY_PARTICLE_AIR_COLLISION, particleAirCollision);
        store.putDefault(KEY_PARTICLE_PARALLEL_EXTRACT, particleParallelExtract);
    }

    void applySysPropOverrides() {
        guiItemGlintSplit = Dx12ConfigStore.loadBoolSysPropOverride(KEY_GUI_ITEM_GLINT_SPLIT, guiItemGlintSplit);
        textEffectMerge = Dx12ConfigStore.loadBoolSysPropOverride(KEY_TEXT_EFFECT_MERGE, textEffectMerge);
        debugChartMerge = Dx12ConfigStore.loadBoolSysPropOverride(KEY_DEBUG_CHART_MERGE, debugChartMerge);
        fontAntiThrash = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FONT_ANTI_THRASH, fontAntiThrash);
        entityRendererCache = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ENTITY_RENDERER_CACHE, entityRendererCache);
        beLightCache = Dx12ConfigStore.loadBoolSysPropOverride(KEY_BE_LIGHT_CACHE, beLightCache);
        entityShadowCache = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ENTITY_SHADOW_CACHE, entityShadowCache);
        cullBoxMemo = Dx12ConfigStore.loadBoolSysPropOverride(KEY_CULL_BOX_MEMO, cullBoxMemo);
        entityStateReuse = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ENTITY_STATE_REUSE, entityStateReuse);
        submitPosePool = Dx12ConfigStore.loadBoolSysPropOverride(KEY_SUBMIT_POSE_POOL, submitPosePool);
        idleBeTicks = Dx12ConfigStore.loadBoolSysPropOverride(KEY_IDLE_BE_TICKS, idleBeTicks);
        outlineScissor = Dx12ConfigStore.loadBoolSysPropOverride(KEY_OUTLINE_SCISSOR, outlineScissor);
        spriteMipRelease = Dx12ConfigStore.loadBoolSysPropOverride(KEY_SPRITE_MIP_RELEASE, spriteMipRelease);
        blockStateCacheBatch = Dx12ConfigStore.loadBoolSysPropOverride(KEY_BLOCK_STATE_CACHE_BATCH, blockStateCacheBatch);
        zipPackIndex = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ZIP_PACK_INDEX, zipPackIndex);
        vectorInterner = Dx12ConfigStore.loadBoolSysPropOverride(KEY_VECTOR_INTERNER, vectorInterner);
        enclosedFluidCull = Dx12ConfigStore.loadBoolSysPropOverride(KEY_ENCLOSED_FLUID_CULL, enclosedFluidCull);
        paneCapCull = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PANE_CAP_CULL, paneCapCull);
        fullCubeShapeCanon = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FULL_CUBE_SHAPE_CANON, fullCubeShapeCanon);
        cubeModelSharedVerts = Dx12ConfigStore.loadBoolSysPropOverride(KEY_CUBE_MODEL_SHARED_VERTS, cubeModelSharedVerts);
        weatherFarPlaneCap = Dx12ConfigStore.loadBoolSysPropOverride(KEY_WEATHER_FAR_PLANE_CAP, weatherFarPlaneCap);
        bufferGeometricGrowth = Dx12ConfigStore.loadBoolSysPropOverride(KEY_BUFFER_GEOMETRIC_GROWTH, bufferGeometricGrowth);
        opaqueBatchPipelineSort = Dx12ConfigStore.loadBoolSysPropOverride(KEY_OPAQUE_BATCH_PIPELINE_SORT, opaqueBatchPipelineSort);
        renderTypeHashLookup = Dx12ConfigStore.loadBoolSysPropOverride(KEY_RENDER_TYPE_HASH_LOOKUP, renderTypeHashLookup);
        particleCornerCache = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PARTICLE_CORNER_CACHE, particleCornerCache);
        particleLightCache = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PARTICLE_LIGHT_CACHE, particleLightCache);
        particleAirCollision = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PARTICLE_AIR_COLLISION, particleAirCollision);
        particleParallelExtract = Dx12ConfigStore.loadBoolSysPropOverride(KEY_PARTICLE_PARALLEL_EXTRACT, particleParallelExtract);
    }
}
