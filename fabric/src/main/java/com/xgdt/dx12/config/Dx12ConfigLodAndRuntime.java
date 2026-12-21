package com.xgdt.dx12.config;

/**
 * LOD, profiling, HZB, FPS overlay, core culling/threading, and Reflex AntiLag settings.
 */
final class Dx12ConfigLodAndRuntime {
    private static final String KEY_LOD_ENABLED = "lod_enabled";
    private static final String KEY_LOD_DISTANCE = "lod_distance";
    private static final String KEY_LOD_QUALITY = "lod_quality";
    private static final String KEY_LOD_CACHE = "lod_cache";
    /** 调试探针：1 = 体素 LOD 用「mip 热图」着色，品红 = 该面没有 sprite 矩形。 */
    private static final String KEY_LOD_DEBUG = "lod_debug";
    /** 分段计时：1 = 每 300 帧输出 P50/P51/P52 各阶段 CPU 耗时（诊断性能瓶颈）。 */
    static final String KEY_PROF = "prof";
    /** 体素 LOD 深度遮挡剔除（HZB）开关。 */
    private static final String KEY_HZB = "hzb";
    /** FPS / 1% Low / 0.1% Low 屏幕覆盖层开关。 */
    static final String KEY_SHOW_FPS = "show_fps";
    /** 近圈 1 方块精度的半径（方块，384..1024）。 */
    private static final String KEY_LOD_NEAR = "lod_near_detail";
    /** 跨树种树叶邻面剔除（默认开启）。 */
    private static final String KEY_CULL_LEAVES_CROSS_SPECIES = "cullLeavesCrossSpecies";
    /** 红树根邻面剔除（默认开启）。 */
    private static final String KEY_CULL_MANGROVE_ROOTS = "cullMangroveRoots";
    /** 原版工作线程优先级调优（默认开启）。 */
    private static final String KEY_TUNE_VANILLA_THREAD_PRIORITIES = "tuneVanillaThreadPriorities";
    /** 静态方块实体渲染缓存（默认开启）。 */
    private static final String KEY_STATIC_BE_CACHE = "staticBeCache";
    /** 粒子快速提取路径（默认开启）。 */
    private static final String KEY_FAST_PARTICLE_EXTRACT = "fastParticleExtract";
    /** GUI 物品图章节流（默认开启）。 */
    private static final String KEY_GUI_ITEM_STAMP_THROTTLE = "guiItemStampThrottle";
    /** Reflex AntiLag 低延迟模式：0 = 关闭，1 = 开启，2 = 开启 + 增强。 */
    private static final String KEY_REFLEX_MODE = "reflex_mode";
    /** Reflex 后端：0 = 自动（优先原生 NVIDIA Reflex），1 = 强制软件调度。 */
    private static final String KEY_REFLEX_BACKEND = "reflex_backend";
    /** 软件调度手动对齐偏移（微秒，-2000..+2000）。 */
    private static final String KEY_REFLEX_OFFSET_US = "reflex_offset_us";

    private final Dx12ConfigStore store;

    /** LOD 远视距开关：0 = 关闭，1 = 开启。 */
    private int lodEnabled = 0;
    /** LOD 渲染距离（区块，{@link Dx12Config#LOD_DISTANCE_MIN}..{@link Dx12Config#LOD_DISTANCE_MAX}）；上限表示不限制。 */
    private int lodDistance = 256;
    /** LOD 网格精度档位：0 = 低（每 4 区块合并），1 = 中（每 2 区块），2 = 高（每区块）。 */
    private int lodQuality = 1;
    /** 调试探针：1 = 体素 LOD 输出 mip 热图（品红 = 没有 sprite 矩形）。 */
    private int lodDebug = 0;
    /** LOD 解码数据持久化缓存开关：0 = 关闭，1 = 开启（写入存档目录下的 gl4dx12_lod）。 */
    private int lodCache = 1;
    /** 分段计时开关：1 = 输出 P50/P51/P52 阶段耗时。 */
    private int prof = 0;
    /** 体素 LOD 的 GPU 深度遮挡剔除（HZB）：1 = 开启（默认），0 = 关闭回退纯视锥剔除。 */
    private int hzb = 1;
    /** FPS / 1% Low / 0.1% Low 覆盖层开关：1 = 开启（默认），0 = 关闭。 */
    private int showFps = 1;
    /**
     * 近圈 1 方块精度的半径（方块）。越大，远处越细腻、面数越多；
     * 几何移进显存后余量很足，默认从 640 提到 768（接近 Voxy 的 770m）。
     */
    private int lodNearDetail = 768;
    private boolean cullLeavesCrossSpecies = true;
    private boolean cullMangroveRoots = true;
    private boolean tuneVanillaThreadPriorities = true;
    private boolean staticBeCache = true;
    private boolean fastParticleExtract = true;
    private boolean guiItemStampThrottle = true;
    private int reflexMode = 0;
    private int reflexBackend = 0;
    private int reflexOffsetUs = 0;

    Dx12ConfigLodAndRuntime(Dx12ConfigStore store) {
        this.store = store;
    }

    int getLodEnabled() { return lodEnabled; }
    void setLodEnabled(int enabled) {
        this.lodEnabled = enabled == 1 ? 1 : 0;
        store.setInt(KEY_LOD_ENABLED, this.lodEnabled);
    }

    /** LOD 是否应当生效（开关打开即生效，实际可见性由视距差决定）。 */
    boolean isLodActive() { return this.lodEnabled == 1; }

    int getLodDistance() { return lodDistance; }
    void setLodDistance(int distance) {
        this.lodDistance = Math.max(Dx12Config.LOD_DISTANCE_MIN,
            Math.min(Dx12Config.LOD_DISTANCE_MAX, distance));
        store.setInt(KEY_LOD_DISTANCE, this.lodDistance);
    }

    int getLodQuality() { return lodQuality; }
    void setLodQuality(int quality) {
        this.lodQuality = Math.max(0, Math.min(2, quality));
        store.setInt(KEY_LOD_QUALITY, this.lodQuality);
    }

    int getLodCache() { return lodCache; }
    void setLodCache(int enabled) {
        this.lodCache = enabled == 1 ? 1 : 0;
        store.setInt(KEY_LOD_CACHE, this.lodCache);
    }

    /** 调试探针开关：1 = 体素 LOD 输出 mip 热图。 */
    int getLodDebug() { return lodDebug; }
    void setLodDebug(int enabled) {
        this.lodDebug = enabled == 1 ? 1 : 0;
        store.setInt(KEY_LOD_DEBUG, this.lodDebug);
    }

    /** 分段计时开关。 */
    int getProf() { return prof; }
    void setProf(int enabled) {
        this.prof = enabled == 1 ? 1 : 0;
        store.props.setProperty(KEY_PROF, String.valueOf(this.prof));
        syncProfOverlay();
        store.save();
    }

    void setProfRaw(String value) {
        this.prof = Dx12ConfigStore.parseBool(value, false) ? 1 : 0;
        syncProfOverlay();
    }

    void syncProfOverlay() {
        com.xgdt.dx12.dx12.Dx12RenderProf.ENABLED =
            com.xgdt.dx12.dx12.Dx12Native.PROF || this.prof == 1;
    }

    /** 近圈 1 方块精度的半径（方块）。 */
    int getLodNearDetail() { return lodNearDetail; }
    void setLodNearDetail(int radius) {
        this.lodNearDetail = Math.max(384, Math.min(1024, radius));
        store.setInt(KEY_LOD_NEAR, this.lodNearDetail);
    }

    /** 体素 LOD 的 GPU 深度遮挡剔除（HZB）开关。 */
    int getHzb() { return hzb; }
    void setHzb(int enabled) {
        this.hzb = enabled == 1 ? 1 : 0;
        store.setInt(KEY_HZB, this.hzb);
    }

    /** FPS / 1% Low / 0.1% Low 覆盖层开关。 */
    int getShowFps() { return showFps; }
    boolean isShowFps() { return showFps == 1; }
    void setShowFps(int enabled) {
        this.showFps = enabled == 1 ? 1 : 0;
        store.props.setProperty(KEY_SHOW_FPS, String.valueOf(this.showFps));
        syncFpsOverlay();
        store.save();
    }

    void setShowFpsRaw(String value) {
        this.showFps = Dx12ConfigStore.parseBool(value, true) ? 1 : 0;
        syncFpsOverlay();
    }

    void syncFpsOverlay() {
        com.xgdt.dx12.dx12.Dx12FpsOverlay.enabled = this.showFps == 1;
    }

    boolean isCullLeavesCrossSpecies() { return cullLeavesCrossSpecies; }
    void setCullLeavesCrossSpecies(boolean enabled) {
        this.cullLeavesCrossSpecies = enabled;
        store.setBool(KEY_CULL_LEAVES_CROSS_SPECIES, enabled);
    }

    boolean isCullMangroveRoots() { return cullMangroveRoots; }
    void setCullMangroveRoots(boolean enabled) {
        this.cullMangroveRoots = enabled;
        store.setBool(KEY_CULL_MANGROVE_ROOTS, enabled);
    }

    boolean isTuneVanillaThreadPriorities() { return tuneVanillaThreadPriorities; }
    void setTuneVanillaThreadPriorities(boolean enabled) {
        this.tuneVanillaThreadPriorities = enabled;
        store.setBool(KEY_TUNE_VANILLA_THREAD_PRIORITIES, enabled);
    }

    boolean isStaticBeCache() { return staticBeCache; }
    void setStaticBeCache(boolean enabled) {
        this.staticBeCache = enabled;
        store.setBool(KEY_STATIC_BE_CACHE, enabled);
    }

    boolean isFastParticleExtract() { return fastParticleExtract; }
    void setFastParticleExtract(boolean enabled) {
        this.fastParticleExtract = enabled;
        store.setBool(KEY_FAST_PARTICLE_EXTRACT, enabled);
    }

    boolean isGuiItemStampThrottle() { return guiItemStampThrottle; }
    void setGuiItemStampThrottle(boolean enabled) {
        this.guiItemStampThrottle = enabled;
        store.setBool(KEY_GUI_ITEM_STAMP_THROTTLE, enabled);
    }

    int getReflexMode() { return reflexMode; }
    void setReflexMode(int mode) {
        this.reflexMode = Math.max(0, Math.min(2, mode));
        store.setInt(KEY_REFLEX_MODE, this.reflexMode);
    }

    int getReflexBackend() { return reflexBackend; }
    void setReflexBackend(int backend) {
        this.reflexBackend = backend == 1 ? 1 : 0;
        store.setInt(KEY_REFLEX_BACKEND, this.reflexBackend);
    }

    int getReflexOffsetUs() { return reflexOffsetUs; }
    void setReflexOffsetUs(int offsetUs) {
        this.reflexOffsetUs = Math.max(-2000, Math.min(2000, offsetUs));
        store.setInt(KEY_REFLEX_OFFSET_US, this.reflexOffsetUs);
    }

    void loadFromProps() {
        lodEnabled = store.getInt(KEY_LOD_ENABLED, "0", 0) == 1 ? 1 : 0;
        lodDistance = Math.max(Dx12Config.LOD_DISTANCE_MIN,
            Math.min(Dx12Config.LOD_DISTANCE_MAX, store.getInt(KEY_LOD_DISTANCE, "256", 256)));
        lodQuality = Math.max(0, Math.min(2, store.getInt(KEY_LOD_QUALITY, "1", 1)));
        lodDebug = store.getInt(KEY_LOD_DEBUG, "0", 0) == 1 ? 1 : 0;
        lodCache = store.getInt(KEY_LOD_CACHE, "1", 1) == 1 ? 1 : 0;
        prof = store.getInt(KEY_PROF, "0", 0) == 1 ? 1 : 0;
        hzb = store.getInt(KEY_HZB, "1", 1) == 1 ? 1 : 0;
        showFps = store.getInt(KEY_SHOW_FPS, "1", 1) == 1 ? 1 : 0;
        lodNearDetail = Math.max(384, Math.min(1024, store.getInt(KEY_LOD_NEAR, "768", 768)));
        cullLeavesCrossSpecies = store.loadBoolWithSysProp(KEY_CULL_LEAVES_CROSS_SPECIES, true);
        cullMangroveRoots = store.loadBoolWithSysProp(KEY_CULL_MANGROVE_ROOTS, true);
        tuneVanillaThreadPriorities = store.loadBoolWithSysProp(KEY_TUNE_VANILLA_THREAD_PRIORITIES, true);
        staticBeCache = store.loadBoolWithSysProp(KEY_STATIC_BE_CACHE, true);
        fastParticleExtract = store.loadBoolWithSysProp(KEY_FAST_PARTICLE_EXTRACT, true);
        guiItemStampThrottle = store.loadBoolWithSysProp(KEY_GUI_ITEM_STAMP_THROTTLE, true);
        reflexMode = Math.max(0, Math.min(2, store.getInt(KEY_REFLEX_MODE, "0", 0)));
        reflexBackend = store.getInt(KEY_REFLEX_BACKEND, "0", 0) == 1 ? 1 : 0;
        reflexOffsetUs = Math.max(-2000, Math.min(2000, store.getInt(KEY_REFLEX_OFFSET_US, "0", 0)));
    }

    void initDefaults() {
        store.putDefault(KEY_LOD_ENABLED, lodEnabled);
        store.putDefault(KEY_LOD_DISTANCE, lodDistance);
        store.putDefault(KEY_LOD_QUALITY, lodQuality);
        store.putDefault(KEY_LOD_CACHE, lodCache);
        store.putDefault(KEY_SHOW_FPS, showFps);
        store.putDefault(KEY_CULL_LEAVES_CROSS_SPECIES, cullLeavesCrossSpecies);
        store.putDefault(KEY_CULL_MANGROVE_ROOTS, cullMangroveRoots);
        store.putDefault(KEY_TUNE_VANILLA_THREAD_PRIORITIES, tuneVanillaThreadPriorities);
        store.putDefault(KEY_STATIC_BE_CACHE, staticBeCache);
        store.putDefault(KEY_FAST_PARTICLE_EXTRACT, fastParticleExtract);
        store.putDefault(KEY_GUI_ITEM_STAMP_THROTTLE, guiItemStampThrottle);
        store.putDefault(KEY_REFLEX_MODE, reflexMode);
        store.putDefault(KEY_REFLEX_BACKEND, reflexBackend);
        store.putDefault(KEY_REFLEX_OFFSET_US, reflexOffsetUs);
    }

    void applySysPropOverrides() {
        cullLeavesCrossSpecies = Dx12ConfigStore.loadBoolSysPropOverride(KEY_CULL_LEAVES_CROSS_SPECIES, cullLeavesCrossSpecies);
        cullMangroveRoots = Dx12ConfigStore.loadBoolSysPropOverride(KEY_CULL_MANGROVE_ROOTS, cullMangroveRoots);
        tuneVanillaThreadPriorities = Dx12ConfigStore.loadBoolSysPropOverride(KEY_TUNE_VANILLA_THREAD_PRIORITIES, tuneVanillaThreadPriorities);
        staticBeCache = Dx12ConfigStore.loadBoolSysPropOverride(KEY_STATIC_BE_CACHE, staticBeCache);
        fastParticleExtract = Dx12ConfigStore.loadBoolSysPropOverride(KEY_FAST_PARTICLE_EXTRACT, fastParticleExtract);
        guiItemStampThrottle = Dx12ConfigStore.loadBoolSysPropOverride(KEY_GUI_ITEM_STAMP_THROTTLE, guiItemStampThrottle);
    }
}
