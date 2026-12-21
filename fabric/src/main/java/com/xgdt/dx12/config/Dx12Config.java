package com.xgdt.dx12.config;

import java.io.*;
import java.nio.file.*;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Simple config manager for GL4DX12 mod using Java Properties.
 * Stores settings in {game_dir}/config/gl4dx12.properties
 */
public class Dx12Config {
    private static final Logger LOGGER = LoggerFactory.getLogger("Dx12Config");
    private static final String FILE_NAME = "config/gl4dx12.properties";

    private static final String KEY_AA_MODE = "aa_mode";
    private static final String KEY_RENDER_SCALE = "render_scale";
    private static final String KEY_UPSCALE_MODE = "upscale_mode";
    private static final String KEY_UPSCALE_SHARPNESS = "upscale_sharpness";
    private static final String KEY_FRAME_GEN = "frame_gen";
    private static final String KEY_FRAME_GEN_FRAMES = "frame_gen_frames";
    private static final String KEY_FRAME_GEN_STRENGTH = "frame_gen_strength";
    private static final String KEY_NGX_APP_ID = "ngx_app_id";
    private static final String KEY_NGX_PROJECT_ID = "ngx_project_id";
    private static final String KEY_DLSS_SR = "dlss_sr";
    private static final String KEY_DLSS_QUALITY = "dlss_quality";
    private static final String KEY_DLSS_PRESET = "dlss_preset";
    private static final String KEY_DLSS_FG = "dlss_fg";
    private static final String KEY_DLSS_FG_FRAMES = "dlss_fg_frames";
    private static final String KEY_XESS_SR = "xess_sr";
    private static final String KEY_XESS_QUALITY = "xess_quality";
    private static final String KEY_LOD_ENABLED = "lod_enabled";
    private static final String KEY_LOD_DISTANCE = "lod_distance";
    private static final String KEY_LOD_QUALITY = "lod_quality";
    private static final String KEY_LOD_CACHE = "lod_cache";
    /** 调试探针：1 = 体素 LOD 用「mip 热图」着色，品红 = 该面没有 sprite 矩形。 */
    private static final String KEY_LOD_DEBUG = "lod_debug";
    /** 分段计时：1 = 每 300 帧输出 P50/P51/P52 各阶段 CPU 耗时（诊断性能瓶颈）。 */
    private static final String KEY_PROF = "prof";
    /** 体素 LOD 深度遮挡剔除（HZB）开关。 */
    private static final String KEY_HZB = "hzb";
    /** FPS / 1% Low / 0.1% Low 屏幕覆盖层开关。 */
    private static final String KEY_SHOW_FPS = "show_fps";
    /** 近圈 1 方块精度的半径（方块，384..1024）。 */
    private static final String KEY_LOD_NEAR = "lod_near_detail";
    /** 跨树种树叶邻面剔除（默认开启）。 */
    private static final String KEY_CULL_LEAVES_CROSS_SPECIES = "cullLeavesCrossSpecies";
    /** 红树根邻面剔除（默认开启）。 */
    private static final String KEY_CULL_MANGROVE_ROOTS = "cullMangroveRoots";
    /** 原版工作线程优先级调优（默认开启）。 */
    private static final String KEY_TUNE_VANILLA_THREAD_PRIORITIES = "tuneVanillaThreadPriorities";
    /** 自适应区块上传预算（默认开启）。 */
    private static final String KEY_ADAPTIVE_UPLOAD_BUDGET = "adaptiveUploadBudget";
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

    // Wave 0A: Perf / Engine toggles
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
    private static final String KEY_DEFERRED_SKY = "deferredSky";
    private static final String KEY_FANCY_CLOUD_PREPASS = "fancyCloudPrepass";
    private static final String KEY_VIS_SET_LONG = "visSetLong";
    private static final String KEY_FRUSTUM_OCTREE_CACHE = "frustumOctreeCache";
    private static final String KEY_NEAREST_PLANE_QUAD_SORT = "nearestPlaneQuadSort";
    private static final String KEY_ZERO_VANILLA_BUILDER_POOL = "zeroVanillaBuilderPool";
    private static final String KEY_TEXTURE_TICK_DEFER = "textureTickDefer";
    private static final String KEY_ANIMATED_SPRITE_ORDER = "animatedSpriteOrder";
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

    // Wave 0A: Clean Extra visual toggles
    private static final String KEY_ANIM_WATER_STILL = "animWaterStill";
    private static final String KEY_ANIM_WATER_FLOW = "animWaterFlow";
    private static final String KEY_ANIM_LAVA_STILL = "animLavaStill";
    private static final String KEY_ANIM_LAVA_FLOW = "animLavaFlow";
    private static final String KEY_ANIM_FIRE = "animFire";
    private static final String KEY_ANIM_PORTAL = "animPortal";
    private static final String KEY_ANIM_SCULK = "animSculk";
    private static final String KEY_ANIM_BLOCKS_MASTER = "animBlocksMaster";
    private static final String KEY_PARTICLES_MASTER = "particlesMaster";
    private static final String KEY_PARTICLE_BLOCK_BREAK = "particleBlockBreak";
    private static final String KEY_PARTICLE_BLOCK_BREAKING = "particleBlockBreaking";
    private static final String KEY_PARTICLE_RAIN_SPLASH = "particleRainSplash";
    private static final String KEY_FOG_MASTER = "fogMaster";
    private static final String KEY_FOG_OVERWORLD = "fogOverworld";
    private static final String KEY_FOG_NETHER = "fogNether";
    private static final String KEY_FOG_END = "fogEnd";
    private static final String KEY_FOG_WATER = "fogWater";
    private static final String KEY_FOG_LAVA = "fogLava";
    private static final String KEY_FOG_POWDER_SNOW = "fogPowderSnow";
    private static final String KEY_RENDER_ITEM_FRAME = "renderItemFrame";
    private static final String KEY_RENDER_ARMOR_STAND = "renderArmorStand";
    private static final String KEY_RENDER_PAINTING = "renderPainting";
    private static final String KEY_RENDER_PISTON = "renderPiston";
    private static final String KEY_RENDER_BEACON_BEAM = "renderBeaconBeam";
    private static final String KEY_BEACON_BEAM_MAX_HEIGHT = "beaconBeamMaxHeight";
    private static final String KEY_RENDER_PLAYER_NAME_TAG = "renderPlayerNameTag";
    private static final String KEY_RENDER_ARMOR_STAND_NAME_TAG = "renderArmorStandNameTag";
    private static final String KEY_RENDER_ITEM_FRAME_NAME_TAG = "renderItemFrameNameTag";
    private static final String KEY_SKY_SUN = "skySun";
    private static final String KEY_SKY_MOON = "skyMoon";
    private static final String KEY_SKY_STARS = "skyStars";
    private static final String KEY_SKY_GRADIENT = "skyGradient";
    private static final String KEY_RENDER_RAIN_SNOW = "renderRainSnow";
    private static final String KEY_BIOME_COLORS = "biomeColors";
    private static final String KEY_INSTANT_SNEAK = "instantSneak";
    private static final String KEY_PREVENT_POST_SHADERS = "preventPostShaders";

    /** LOD 距离滑块的下限（区块）。 */
    public static final int LOD_DISTANCE_MIN = 32;
    /** LOD 距离滑块的上限（区块）；取该值表示「不限制」，即渲染到几何预算允许的最远处。 */
    public static final int LOD_DISTANCE_MAX = 1024;

    private static Dx12Config instance;
    private final Properties props = new Properties();
    private final Path configPath;
    
    private int aaMode = 1; // default: FXAA
    /** 内部渲染分辨率百分比（50..100）。100 = 原生分辨率。 */
    private int renderScale = 100;
    /** 上采样滤镜：0 = 双线性，1 = CAS 锐化。 */
    private int upscaleMode = 0;
    /** CAS 锐化强度（0..100）。 */
    private int upscaleSharpness = 60;
    /** 帧生成开关：0 = 关闭，1 = 开启（每个真实帧后再显示插值帧）。 */
    private int frameGen = 0;
    /** 自研插帧每个真实帧额外生成的帧数：1..5（即 2x..6x）。 */
    private int frameGenFrames = 1;
    /** 插值帧权重（0..100）：越大越靠近当前真实帧。 */
    private int frameGenStrength = 50;
    /** NVIDIA NGX（DLSS）Application ID：NVIDIA 分配的十进制数字，留空则 DLSS 通道关闭。 */
    private String ngxAppId = "";
    /** NGX Project ID：没有 App ID 时的替代标识（同样留空则关闭）。 */
    private String ngxProjectId = "";
    /** DLSS 超分开光：0 = 关闭，1 = 开启。 */
    private int dlssSr = 0;
    /** DLSS 质量档位：0=DLAA, 1=Quality, 2=Balanced, 3=Performance, 4=UltraPerformance, 5=Custom。 */
    private int dlssQuality = 1;
    /** DLSS 渲染预设：0=Default, 10=J, 11=K, 12=L, 13=M。 */
    private int dlssPreset = 11;
    /** DLSS 帧生成开关：0 = 关闭，1 = 开启。 */
    private int dlssFg = 0;
    /** 每个真实帧额外生成的帧数：1=2x, 2=3x, 3=4x, 4=5x, 5=6x。 */
    private int dlssFgFrames = 1;
    /** Intel XeSS 超分开关：0 = 关闭，1 = 开启（与 DLSS 超分互斥）。 */
    private int xessSr = 0;
    /** XeSS 质量档位：0=AA, 1=Quality, 2=Balanced, 3=Performance, 4=UltraPerformance。 */
    private int xessQuality = 1;
    /** LOD 远视距开关：0 = 关闭，1 = 开启。 */
    private int lodEnabled = 0;
    /** LOD 渲染距离（区块，{@link #LOD_DISTANCE_MIN}..{@link #LOD_DISTANCE_MAX}）；上限表示不限制。 */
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
    private boolean adaptiveUploadBudget = true;
    private boolean staticBeCache = true;
    private boolean fastParticleExtract = true;
    private boolean guiItemStampThrottle = true;
    private int reflexMode = 0;
    private int reflexBackend = 0;
    private int reflexOffsetUs = 0;

    // Wave 0A: Perf / Engine toggles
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
    private volatile boolean deferredSky = true;
    private volatile boolean fancyCloudPrepass = true;
    private volatile boolean visSetLong = true;
    private volatile boolean frustumOctreeCache = true;
    private volatile boolean nearestPlaneQuadSort = true;
    private volatile boolean zeroVanillaBuilderPool = true;
    private volatile boolean textureTickDefer = true;
    private volatile boolean animatedSpriteOrder = true;
    private volatile boolean clientLightBudget = true;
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

    // Wave 0A: Clean Extra visual toggles
    private volatile boolean animWaterStill = true;
    private volatile boolean animWaterFlow = true;
    private volatile boolean animLavaStill = true;
    private volatile boolean animLavaFlow = true;
    private volatile boolean animFire = true;
    private volatile boolean animPortal = true;
    private volatile boolean animSculk = true;
    private volatile boolean animBlocksMaster = true;
    private volatile boolean particlesMaster = true;
    private volatile boolean particleBlockBreak = true;
    private volatile boolean particleBlockBreaking = true;
    private volatile boolean particleRainSplash = true;
    private volatile boolean fogMaster = true;
    private volatile boolean fogOverworld = true;
    private volatile boolean fogNether = true;
    private volatile boolean fogEnd = true;
    private volatile boolean fogWater = true;
    private volatile boolean fogLava = true;
    private volatile boolean fogPowderSnow = true;
    private volatile boolean renderItemFrame = true;
    private volatile boolean renderArmorStand = true;
    private volatile boolean renderPainting = true;
    private volatile boolean renderPiston = true;
    private volatile boolean renderBeaconBeam = true;
    private volatile int beaconBeamMaxHeight = 256;
    private volatile boolean renderPlayerNameTag = true;
    private volatile boolean renderArmorStandNameTag = true;
    private volatile boolean renderItemFrameNameTag = true;
    private volatile boolean skySun = true;
    private volatile boolean skyMoon = true;
    private volatile boolean skyStars = true;
    private volatile boolean skyGradient = true;
    private volatile boolean renderRainSnow = true;
    private volatile boolean biomeColors = true;
    private volatile boolean instantSneak = false;
    private volatile boolean preventPostShaders = false;

    private Dx12Config() {
        configPath = Path.of(System.getProperty("user.dir"), FILE_NAME);
        load();
    }

    public static Dx12Config getInstance() {
        if (instance == null) {
            instance = new Dx12Config();
        }
        return instance;
    }

    public int getAaMode() { return aaMode; }
    
    public void setAaMode(int mode) {
        this.aaMode = mode;
        props.setProperty(KEY_AA_MODE, String.valueOf(mode));
        save();
    }

    public int getRenderScale() { return renderScale; }

    public void setRenderScale(int scale) {
        this.renderScale = Math.max(50, Math.min(100, scale));
        props.setProperty(KEY_RENDER_SCALE, String.valueOf(this.renderScale));
        save();
    }

    public int getUpscaleMode() { return upscaleMode; }

    public void setUpscaleMode(int mode) {
        this.upscaleMode = mode == 1 ? 1 : 0;
        props.setProperty(KEY_UPSCALE_MODE, String.valueOf(this.upscaleMode));
        save();
    }

    public int getUpscaleSharpness() { return upscaleSharpness; }

    public void setUpscaleSharpness(int sharpness) {
        this.upscaleSharpness = Math.max(0, Math.min(100, sharpness));
        props.setProperty(KEY_UPSCALE_SHARPNESS, String.valueOf(this.upscaleSharpness));
        save();
    }

    public int getFrameGen() { return frameGen; }

    public void setFrameGen(int enabled) {
        this.frameGen = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_FRAME_GEN, String.valueOf(this.frameGen));
        save();
    }

    public int getFrameGenFrames() { return frameGenFrames; }

    public void setFrameGenFrames(int frames) {
        this.frameGenFrames = Math.max(1, Math.min(5, frames));
        props.setProperty(KEY_FRAME_GEN_FRAMES, String.valueOf(this.frameGenFrames));
        save();
    }

    public int getFrameGenStrength() { return frameGenStrength; }

    public void setFrameGenStrength(int strength) {
        this.frameGenStrength = Math.max(0, Math.min(100, strength));
        props.setProperty(KEY_FRAME_GEN_STRENGTH, String.valueOf(this.frameGenStrength));
        save();
    }

    public String getNgxAppId() { return ngxAppId; }

    public void setNgxAppId(String appId) {
        this.ngxAppId = appId == null ? "" : appId.trim();
        props.setProperty(KEY_NGX_APP_ID, this.ngxAppId);
        save();
    }

    public int getDlssSr() { return dlssSr; }

    public void setDlssSr(int enabled) {
        this.dlssSr = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_DLSS_SR, String.valueOf(this.dlssSr));
        save();
    }

    public int getDlssQuality() { return dlssQuality; }

    public void setDlssQuality(int quality) {
        this.dlssQuality = Math.max(0, Math.min(5, quality));
        props.setProperty(KEY_DLSS_QUALITY, String.valueOf(this.dlssQuality));
        save();
    }

    public int getDlssPreset() { return dlssPreset; }

    public void setDlssPreset(int preset) {
        // 只接受 NGX 当前支持的预设值；其他值回落到 K。
        if (preset != 0 && preset != 10 && preset != 11 && preset != 12 && preset != 13) {
            preset = 11;
        }
        this.dlssPreset = preset;
        props.setProperty(KEY_DLSS_PRESET, String.valueOf(this.dlssPreset));
        save();
    }

    public int getDlssFg() { return dlssFg; }

    public void setDlssFg(int enabled) {
        this.dlssFg = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_DLSS_FG, String.valueOf(this.dlssFg));
        save();
    }

    public int getDlssFgFrames() { return dlssFgFrames; }

    public void setDlssFgFrames(int frames) {
        this.dlssFgFrames = Math.max(1, Math.min(5, frames));
        props.setProperty(KEY_DLSS_FG_FRAMES, String.valueOf(this.dlssFgFrames));
        save();
    }

    public int getXessSr() { return xessSr; }

    public void setXessSr(int enabled) {
        this.xessSr = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_XESS_SR, String.valueOf(this.xessSr));
        save();
    }

    public int getXessQuality() { return xessQuality; }

    public void setXessQuality(int quality) {
        this.xessQuality = Math.max(0, Math.min(4, quality));
        props.setProperty(KEY_XESS_QUALITY, String.valueOf(this.xessQuality));
        save();
    }

    public int getLodEnabled() { return lodEnabled; }

    public void setLodEnabled(int enabled) {
        this.lodEnabled = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_LOD_ENABLED, String.valueOf(this.lodEnabled));
        save();
    }

    public int getLodDistance() { return lodDistance; }

    public void setLodDistance(int distance) {
        this.lodDistance = Math.max(LOD_DISTANCE_MIN, Math.min(LOD_DISTANCE_MAX, distance));
        props.setProperty(KEY_LOD_DISTANCE, String.valueOf(this.lodDistance));
        save();
    }

    public int getLodQuality() { return lodQuality; }

    public void setLodQuality(int quality) {
        this.lodQuality = Math.max(0, Math.min(2, quality));
        props.setProperty(KEY_LOD_QUALITY, String.valueOf(this.lodQuality));
        save();
    }

    public int getLodCache() { return lodCache; }

    /** 分段计时开关。 */
    public int getProf() { return prof; }

    public void setProf(int enabled) {
        this.prof = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_PROF, String.valueOf(this.prof));
        com.xgdt.dx12.dx12.Dx12RenderProf.ENABLED =
            com.xgdt.dx12.dx12.Dx12Native.PROF || this.prof == 1;
        save();
    }

    /** 近圈 1 方块精度的半径（方块）。 */
    public int getLodNearDetail() { return lodNearDetail; }

    public void setLodNearDetail(int radius) {
        this.lodNearDetail = Math.max(384, Math.min(1024, radius));
        props.setProperty(KEY_LOD_NEAR, String.valueOf(this.lodNearDetail));
        save();
    }

    /** 体素 LOD 的 GPU 深度遮挡剔除（HZB）开关。 */
    public int getHzb() { return hzb; }

    public void setHzb(int enabled) {
        this.hzb = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_HZB, String.valueOf(this.hzb));
        save();
    }

    /** FPS / 1% Low / 0.1% Low 覆盖层开关。 */
    public int getShowFps() { return showFps; }

    public boolean isShowFps() { return showFps == 1; }

    public void setShowFps(int enabled) {
        this.showFps = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_SHOW_FPS, String.valueOf(this.showFps));
        com.xgdt.dx12.dx12.Dx12FpsOverlay.enabled = this.showFps == 1;
        save();
    }

    public void setShowFps(boolean enabled) {
        setShowFps(enabled ? 1 : 0);
    }

    /** 调试探针开关：1 = 体素 LOD 输出 mip 热图。 */
    public int getLodDebug() { return lodDebug; }

    public void setLodDebug(int enabled) {
        this.lodDebug = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_LOD_DEBUG, String.valueOf(this.lodDebug));
        save();
    }

    public void setLodCache(int enabled) {
        this.lodCache = enabled == 1 ? 1 : 0;
        props.setProperty(KEY_LOD_CACHE, String.valueOf(this.lodCache));
        save();
    }

    public boolean isCullLeavesCrossSpecies() { return cullLeavesCrossSpecies; }

    public void setCullLeavesCrossSpecies(boolean enabled) {
        this.cullLeavesCrossSpecies = enabled;
        props.setProperty(KEY_CULL_LEAVES_CROSS_SPECIES, String.valueOf(enabled));
        save();
    }

    public boolean isCullMangroveRoots() { return cullMangroveRoots; }

    public void setCullMangroveRoots(boolean enabled) {
        this.cullMangroveRoots = enabled;
        props.setProperty(KEY_CULL_MANGROVE_ROOTS, String.valueOf(enabled));
        save();
    }

    public boolean isTuneVanillaThreadPriorities() { return tuneVanillaThreadPriorities; }

    public void setTuneVanillaThreadPriorities(boolean enabled) {
        this.tuneVanillaThreadPriorities = enabled;
        props.setProperty(KEY_TUNE_VANILLA_THREAD_PRIORITIES, String.valueOf(enabled));
        save();
    }

    public boolean isAdaptiveUploadBudget() { return adaptiveUploadBudget; }

    public void setAdaptiveUploadBudget(boolean enabled) {
        this.adaptiveUploadBudget = enabled;
        props.setProperty(KEY_ADAPTIVE_UPLOAD_BUDGET, String.valueOf(enabled));
        save();
    }

    public boolean isStaticBeCache() { return staticBeCache; }

    public void setStaticBeCache(boolean enabled) {
        this.staticBeCache = enabled;
        props.setProperty(KEY_STATIC_BE_CACHE, String.valueOf(enabled));
        save();
    }

    public boolean isFastParticleExtract() { return fastParticleExtract; }

    public void setFastParticleExtract(boolean enabled) {
        this.fastParticleExtract = enabled;
        props.setProperty(KEY_FAST_PARTICLE_EXTRACT, String.valueOf(enabled));
        save();
    }

    public boolean isGuiItemStampThrottle() { return guiItemStampThrottle; }

    public void setGuiItemStampThrottle(boolean enabled) {
        this.guiItemStampThrottle = enabled;
        props.setProperty(KEY_GUI_ITEM_STAMP_THROTTLE, String.valueOf(enabled));
        save();
    }

    public int getReflexMode() { return reflexMode; }

    public void setReflexMode(int mode) {
        this.reflexMode = Math.max(0, Math.min(2, mode));
        props.setProperty(KEY_REFLEX_MODE, String.valueOf(this.reflexMode));
        save();
    }

    public int getReflexBackend() { return reflexBackend; }

    public void setReflexBackend(int backend) {
        this.reflexBackend = backend == 1 ? 1 : 0;
        props.setProperty(KEY_REFLEX_BACKEND, String.valueOf(this.reflexBackend));
        save();
    }

    public int getReflexOffsetUs() { return reflexOffsetUs; }

    public void setReflexOffsetUs(int offsetUs) {
        this.reflexOffsetUs = Math.max(-2000, Math.min(2000, offsetUs));
        props.setProperty(KEY_REFLEX_OFFSET_US, String.valueOf(this.reflexOffsetUs));
        save();
    }

    // Wave 0A: Perf / Engine toggles
    public boolean isGuiItemGlintSplit() { return guiItemGlintSplit; }

    public void setGuiItemGlintSplit(boolean enabled) {
        this.guiItemGlintSplit = enabled;
        props.setProperty(KEY_GUI_ITEM_GLINT_SPLIT, String.valueOf(enabled));
        save();
    }

    public boolean isTextEffectMerge() { return textEffectMerge; }

    public void setTextEffectMerge(boolean enabled) {
        this.textEffectMerge = enabled;
        props.setProperty(KEY_TEXT_EFFECT_MERGE, String.valueOf(enabled));
        save();
    }

    public boolean isDebugChartMerge() { return debugChartMerge; }

    public void setDebugChartMerge(boolean enabled) {
        this.debugChartMerge = enabled;
        props.setProperty(KEY_DEBUG_CHART_MERGE, String.valueOf(enabled));
        save();
    }

    public boolean isFontAntiThrash() { return fontAntiThrash; }

    public void setFontAntiThrash(boolean enabled) {
        this.fontAntiThrash = enabled;
        props.setProperty(KEY_FONT_ANTI_THRASH, String.valueOf(enabled));
        save();
    }

    public boolean isEntityRendererCache() { return entityRendererCache; }

    public void setEntityRendererCache(boolean enabled) {
        this.entityRendererCache = enabled;
        props.setProperty(KEY_ENTITY_RENDERER_CACHE, String.valueOf(enabled));
        save();
    }

    public boolean isBeLightCache() { return beLightCache; }

    public void setBeLightCache(boolean enabled) {
        this.beLightCache = enabled;
        props.setProperty(KEY_BE_LIGHT_CACHE, String.valueOf(enabled));
        save();
    }

    public boolean isEntityShadowCache() { return entityShadowCache; }

    public void setEntityShadowCache(boolean enabled) {
        this.entityShadowCache = enabled;
        props.setProperty(KEY_ENTITY_SHADOW_CACHE, String.valueOf(enabled));
        save();
    }

    public boolean isCullBoxMemo() { return cullBoxMemo; }

    public void setCullBoxMemo(boolean enabled) {
        this.cullBoxMemo = enabled;
        props.setProperty(KEY_CULL_BOX_MEMO, String.valueOf(enabled));
        save();
    }

    public boolean isEntityStateReuse() { return entityStateReuse; }

    public void setEntityStateReuse(boolean enabled) {
        this.entityStateReuse = enabled;
        props.setProperty(KEY_ENTITY_STATE_REUSE, String.valueOf(enabled));
        save();
    }

    public boolean isSubmitPosePool() { return submitPosePool; }

    public void setSubmitPosePool(boolean enabled) {
        this.submitPosePool = enabled;
        props.setProperty(KEY_SUBMIT_POSE_POOL, String.valueOf(enabled));
        save();
    }

    public boolean isIdleBeTicks() { return idleBeTicks; }

    public void setIdleBeTicks(boolean enabled) {
        this.idleBeTicks = enabled;
        props.setProperty(KEY_IDLE_BE_TICKS, String.valueOf(enabled));
        save();
    }

    public boolean isOutlineScissor() { return outlineScissor; }

    public void setOutlineScissor(boolean enabled) {
        this.outlineScissor = enabled;
        props.setProperty(KEY_OUTLINE_SCISSOR, String.valueOf(enabled));
        save();
    }

    public boolean isSpriteMipRelease() { return spriteMipRelease; }

    public void setSpriteMipRelease(boolean enabled) {
        this.spriteMipRelease = enabled;
        props.setProperty(KEY_SPRITE_MIP_RELEASE, String.valueOf(enabled));
        save();
    }

    public boolean isBlockStateCacheBatch() { return blockStateCacheBatch; }

    public void setBlockStateCacheBatch(boolean enabled) {
        this.blockStateCacheBatch = enabled;
        props.setProperty(KEY_BLOCK_STATE_CACHE_BATCH, String.valueOf(enabled));
        save();
    }

    public boolean isZipPackIndex() { return zipPackIndex; }

    public void setZipPackIndex(boolean enabled) {
        this.zipPackIndex = enabled;
        props.setProperty(KEY_ZIP_PACK_INDEX, String.valueOf(enabled));
        save();
    }

    public boolean isVectorInterner() { return vectorInterner; }

    public void setVectorInterner(boolean enabled) {
        this.vectorInterner = enabled;
        props.setProperty(KEY_VECTOR_INTERNER, String.valueOf(enabled));
        save();
    }

    public boolean isEnclosedFluidCull() { return enclosedFluidCull; }

    public void setEnclosedFluidCull(boolean enabled) {
        this.enclosedFluidCull = enabled;
        props.setProperty(KEY_ENCLOSED_FLUID_CULL, String.valueOf(enabled));
        save();
    }

    public boolean isPaneCapCull() { return paneCapCull; }

    public void setPaneCapCull(boolean enabled) {
        this.paneCapCull = enabled;
        props.setProperty(KEY_PANE_CAP_CULL, String.valueOf(enabled));
        save();
    }

    public boolean isFullCubeShapeCanon() { return fullCubeShapeCanon; }

    public void setFullCubeShapeCanon(boolean enabled) {
        this.fullCubeShapeCanon = enabled;
        props.setProperty(KEY_FULL_CUBE_SHAPE_CANON, String.valueOf(enabled));
        save();
    }

    public boolean isCubeModelSharedVerts() { return cubeModelSharedVerts; }

    public void setCubeModelSharedVerts(boolean enabled) {
        this.cubeModelSharedVerts = enabled;
        props.setProperty(KEY_CUBE_MODEL_SHARED_VERTS, String.valueOf(enabled));
        save();
    }

    public boolean isWeatherFarPlaneCap() { return weatherFarPlaneCap; }

    public void setWeatherFarPlaneCap(boolean enabled) {
        this.weatherFarPlaneCap = enabled;
        props.setProperty(KEY_WEATHER_FAR_PLANE_CAP, String.valueOf(enabled));
        save();
    }

    public boolean isBufferGeometricGrowth() { return bufferGeometricGrowth; }

    public void setBufferGeometricGrowth(boolean enabled) {
        this.bufferGeometricGrowth = enabled;
        props.setProperty(KEY_BUFFER_GEOMETRIC_GROWTH, String.valueOf(enabled));
        save();
    }

    public boolean isOpaqueBatchPipelineSort() { return opaqueBatchPipelineSort; }

    public void setOpaqueBatchPipelineSort(boolean enabled) {
        this.opaqueBatchPipelineSort = enabled;
        props.setProperty(KEY_OPAQUE_BATCH_PIPELINE_SORT, String.valueOf(enabled));
        save();
    }

    public boolean isRenderTypeHashLookup() { return renderTypeHashLookup; }

    public void setRenderTypeHashLookup(boolean enabled) {
        this.renderTypeHashLookup = enabled;
        props.setProperty(KEY_RENDER_TYPE_HASH_LOOKUP, String.valueOf(enabled));
        save();
    }

    public boolean isParticleCornerCache() { return particleCornerCache; }

    public void setParticleCornerCache(boolean enabled) {
        this.particleCornerCache = enabled;
        props.setProperty(KEY_PARTICLE_CORNER_CACHE, String.valueOf(enabled));
        save();
    }

    public boolean isParticleLightCache() { return particleLightCache; }

    public void setParticleLightCache(boolean enabled) {
        this.particleLightCache = enabled;
        props.setProperty(KEY_PARTICLE_LIGHT_CACHE, String.valueOf(enabled));
        save();
    }

    public boolean isParticleAirCollision() { return particleAirCollision; }

    public void setParticleAirCollision(boolean enabled) {
        this.particleAirCollision = enabled;
        props.setProperty(KEY_PARTICLE_AIR_COLLISION, String.valueOf(enabled));
        save();
    }

    public boolean isParticleParallelExtract() { return particleParallelExtract; }

    public void setParticleParallelExtract(boolean enabled) {
        this.particleParallelExtract = enabled;
        props.setProperty(KEY_PARTICLE_PARALLEL_EXTRACT, String.valueOf(enabled));
        save();
    }

    public boolean isDeferredSky() { return deferredSky; }

    public void setDeferredSky(boolean enabled) {
        this.deferredSky = enabled;
        props.setProperty(KEY_DEFERRED_SKY, String.valueOf(enabled));
        save();
    }

    public boolean isFancyCloudPrepass() { return fancyCloudPrepass; }

    public void setFancyCloudPrepass(boolean enabled) {
        this.fancyCloudPrepass = enabled;
        props.setProperty(KEY_FANCY_CLOUD_PREPASS, String.valueOf(enabled));
        save();
    }

    public boolean isVisSetLong() { return visSetLong; }

    public void setVisSetLong(boolean enabled) {
        this.visSetLong = enabled;
        props.setProperty(KEY_VIS_SET_LONG, String.valueOf(enabled));
        save();
    }

    public boolean isFrustumOctreeCache() { return frustumOctreeCache; }

    public void setFrustumOctreeCache(boolean enabled) {
        this.frustumOctreeCache = enabled;
        props.setProperty(KEY_FRUSTUM_OCTREE_CACHE, String.valueOf(enabled));
        save();
    }

    public boolean isNearestPlaneQuadSort() { return nearestPlaneQuadSort; }

    public void setNearestPlaneQuadSort(boolean enabled) {
        this.nearestPlaneQuadSort = enabled;
        props.setProperty(KEY_NEAREST_PLANE_QUAD_SORT, String.valueOf(enabled));
        save();
    }

    public boolean isZeroVanillaBuilderPool() { return zeroVanillaBuilderPool; }

    public void setZeroVanillaBuilderPool(boolean enabled) {
        this.zeroVanillaBuilderPool = enabled;
        props.setProperty(KEY_ZERO_VANILLA_BUILDER_POOL, String.valueOf(enabled));
        save();
    }

    public boolean isTextureTickDefer() { return textureTickDefer; }

    public void setTextureTickDefer(boolean enabled) {
        this.textureTickDefer = enabled;
        props.setProperty(KEY_TEXTURE_TICK_DEFER, String.valueOf(enabled));
        save();
    }

    public boolean isAnimatedSpriteOrder() { return animatedSpriteOrder; }

    public void setAnimatedSpriteOrder(boolean enabled) {
        this.animatedSpriteOrder = enabled;
        props.setProperty(KEY_ANIMATED_SPRITE_ORDER, String.valueOf(enabled));
        save();
    }

    public boolean isClientLightBudget() { return clientLightBudget; }

    public void setClientLightBudget(boolean enabled) {
        this.clientLightBudget = enabled;
        props.setProperty(KEY_CLIENT_LIGHT_BUDGET, String.valueOf(enabled));
        save();
    }

    public boolean isOcclusionProfitGate() { return occlusionProfitGate; }

    public void setOcclusionProfitGate(boolean enabled) {
        this.occlusionProfitGate = enabled;
        props.setProperty(KEY_OCCLUSION_PROFIT_GATE, String.valueOf(enabled));
        save();
    }

    public boolean isBackgroundVertexCopy() { return backgroundVertexCopy; }

    public void setBackgroundVertexCopy(boolean enabled) {
        this.backgroundVertexCopy = enabled;
        props.setProperty(KEY_BACKGROUND_VERTEX_COPY, String.valueOf(enabled));
        save();
    }

    public boolean isRecyclePollingSkip() { return recyclePollingSkip; }

    public void setRecyclePollingSkip(boolean enabled) {
        this.recyclePollingSkip = enabled;
        props.setProperty(KEY_RECYCLE_POLLING_SKIP, String.valueOf(enabled));
        save();
    }

    public boolean isTerrainRgss() { return terrainRgss; }

    public void setTerrainRgss(boolean enabled) {
        this.terrainRgss = enabled;
        props.setProperty(KEY_TERRAIN_RGSS, String.valueOf(enabled));
        save();
    }

    public boolean isTerrainFadeIn() { return terrainFadeIn; }

    public void setTerrainFadeIn(boolean enabled) {
        this.terrainFadeIn = enabled;
        props.setProperty(KEY_TERRAIN_FADE_IN, String.valueOf(enabled));
        save();
    }

    public boolean isModCompatXaero() { return modCompatXaero; }

    public void setModCompatXaero(boolean enabled) {
        this.modCompatXaero = enabled;
        props.setProperty(KEY_MOD_COMPAT_XAERO, String.valueOf(enabled));
        save();
    }

    public boolean isModCompatSkinLayers() { return modCompatSkinLayers; }

    public void setModCompatSkinLayers(boolean enabled) {
        this.modCompatSkinLayers = enabled;
        props.setProperty(KEY_MOD_COMPAT_SKIN_LAYERS, String.valueOf(enabled));
        save();
    }

    public boolean isModCompatScalableLux() { return modCompatScalableLux; }

    public void setModCompatScalableLux(boolean enabled) {
        this.modCompatScalableLux = enabled;
        props.setProperty(KEY_MOD_COMPAT_SCALABLE_LUX, String.valueOf(enabled));
        save();
    }

    public boolean isModCompatLambDynLights() { return modCompatLambDynLights; }

    public void setModCompatLambDynLights(boolean enabled) {
        this.modCompatLambDynLights = enabled;
        props.setProperty(KEY_MOD_COMPAT_LAMB_DYN_LIGHTS, String.valueOf(enabled));
        save();
    }

    public boolean isModCompatParticleCore() { return modCompatParticleCore; }

    public void setModCompatParticleCore(boolean enabled) {
        this.modCompatParticleCore = enabled;
        props.setProperty(KEY_MOD_COMPAT_PARTICLE_CORE, String.valueOf(enabled));
        save();
    }

    // Wave 0A: Clean Extra visual toggles
    public boolean isAnimWaterStill() { return animWaterStill; }

    public void setAnimWaterStill(boolean enabled) {
        this.animWaterStill = enabled;
        props.setProperty(KEY_ANIM_WATER_STILL, String.valueOf(enabled));
        save();
    }

    public boolean isAnimWaterFlow() { return animWaterFlow; }

    public void setAnimWaterFlow(boolean enabled) {
        this.animWaterFlow = enabled;
        props.setProperty(KEY_ANIM_WATER_FLOW, String.valueOf(enabled));
        save();
    }

    public boolean isAnimLavaStill() { return animLavaStill; }

    public void setAnimLavaStill(boolean enabled) {
        this.animLavaStill = enabled;
        props.setProperty(KEY_ANIM_LAVA_STILL, String.valueOf(enabled));
        save();
    }

    public boolean isAnimLavaFlow() { return animLavaFlow; }

    public void setAnimLavaFlow(boolean enabled) {
        this.animLavaFlow = enabled;
        props.setProperty(KEY_ANIM_LAVA_FLOW, String.valueOf(enabled));
        save();
    }

    public boolean isAnimFire() { return animFire; }

    public void setAnimFire(boolean enabled) {
        this.animFire = enabled;
        props.setProperty(KEY_ANIM_FIRE, String.valueOf(enabled));
        save();
    }

    public boolean isAnimPortal() { return animPortal; }

    public void setAnimPortal(boolean enabled) {
        this.animPortal = enabled;
        props.setProperty(KEY_ANIM_PORTAL, String.valueOf(enabled));
        save();
    }

    public boolean isAnimSculk() { return animSculk; }

    public void setAnimSculk(boolean enabled) {
        this.animSculk = enabled;
        props.setProperty(KEY_ANIM_SCULK, String.valueOf(enabled));
        save();
    }

    public boolean isAnimBlocksMaster() { return animBlocksMaster; }

    public void setAnimBlocksMaster(boolean enabled) {
        this.animBlocksMaster = enabled;
        props.setProperty(KEY_ANIM_BLOCKS_MASTER, String.valueOf(enabled));
        save();
    }

    public boolean isParticlesMaster() { return particlesMaster; }

    public void setParticlesMaster(boolean enabled) {
        this.particlesMaster = enabled;
        props.setProperty(KEY_PARTICLES_MASTER, String.valueOf(enabled));
        save();
    }

    public boolean isParticleBlockBreak() { return particleBlockBreak; }

    public void setParticleBlockBreak(boolean enabled) {
        this.particleBlockBreak = enabled;
        props.setProperty(KEY_PARTICLE_BLOCK_BREAK, String.valueOf(enabled));
        save();
    }

    public boolean isParticleBlockBreaking() { return particleBlockBreaking; }

    public void setParticleBlockBreaking(boolean enabled) {
        this.particleBlockBreaking = enabled;
        props.setProperty(KEY_PARTICLE_BLOCK_BREAKING, String.valueOf(enabled));
        save();
    }

    public boolean isParticleRainSplash() { return particleRainSplash; }

    public void setParticleRainSplash(boolean enabled) {
        this.particleRainSplash = enabled;
        props.setProperty(KEY_PARTICLE_RAIN_SPLASH, String.valueOf(enabled));
        save();
    }

    public boolean isFogMaster() { return fogMaster; }

    public void setFogMaster(boolean enabled) {
        this.fogMaster = enabled;
        props.setProperty(KEY_FOG_MASTER, String.valueOf(enabled));
        save();
    }

    public boolean isFogOverworld() { return fogOverworld; }

    public void setFogOverworld(boolean enabled) {
        this.fogOverworld = enabled;
        props.setProperty(KEY_FOG_OVERWORLD, String.valueOf(enabled));
        save();
    }

    public boolean isFogNether() { return fogNether; }

    public void setFogNether(boolean enabled) {
        this.fogNether = enabled;
        props.setProperty(KEY_FOG_NETHER, String.valueOf(enabled));
        save();
    }

    public boolean isFogEnd() { return fogEnd; }

    public void setFogEnd(boolean enabled) {
        this.fogEnd = enabled;
        props.setProperty(KEY_FOG_END, String.valueOf(enabled));
        save();
    }

    public boolean isFogWater() { return fogWater; }

    public void setFogWater(boolean enabled) {
        this.fogWater = enabled;
        props.setProperty(KEY_FOG_WATER, String.valueOf(enabled));
        save();
    }

    public boolean isFogLava() { return fogLava; }

    public void setFogLava(boolean enabled) {
        this.fogLava = enabled;
        props.setProperty(KEY_FOG_LAVA, String.valueOf(enabled));
        save();
    }

    public boolean isFogPowderSnow() { return fogPowderSnow; }

    public void setFogPowderSnow(boolean enabled) {
        this.fogPowderSnow = enabled;
        props.setProperty(KEY_FOG_POWDER_SNOW, String.valueOf(enabled));
        save();
    }

    public boolean isRenderItemFrame() { return renderItemFrame; }

    public void setRenderItemFrame(boolean enabled) {
        this.renderItemFrame = enabled;
        props.setProperty(KEY_RENDER_ITEM_FRAME, String.valueOf(enabled));
        save();
    }

    public boolean isRenderArmorStand() { return renderArmorStand; }

    public void setRenderArmorStand(boolean enabled) {
        this.renderArmorStand = enabled;
        props.setProperty(KEY_RENDER_ARMOR_STAND, String.valueOf(enabled));
        save();
    }

    public boolean isRenderPainting() { return renderPainting; }

    public void setRenderPainting(boolean enabled) {
        this.renderPainting = enabled;
        props.setProperty(KEY_RENDER_PAINTING, String.valueOf(enabled));
        save();
    }

    public boolean isRenderPiston() { return renderPiston; }

    public void setRenderPiston(boolean enabled) {
        this.renderPiston = enabled;
        props.setProperty(KEY_RENDER_PISTON, String.valueOf(enabled));
        save();
    }

    public boolean isRenderBeaconBeam() { return renderBeaconBeam; }

    public void setRenderBeaconBeam(boolean enabled) {
        this.renderBeaconBeam = enabled;
        props.setProperty(KEY_RENDER_BEACON_BEAM, String.valueOf(enabled));
        save();
    }

    public int getBeaconBeamMaxHeight() { return beaconBeamMaxHeight; }

    public void setBeaconBeamMaxHeight(int height) {
        this.beaconBeamMaxHeight = clamp(height, 32, 512);
        props.setProperty(KEY_BEACON_BEAM_MAX_HEIGHT, String.valueOf(this.beaconBeamMaxHeight));
        save();
    }

    public boolean isRenderPlayerNameTag() { return renderPlayerNameTag; }

    public void setRenderPlayerNameTag(boolean enabled) {
        this.renderPlayerNameTag = enabled;
        props.setProperty(KEY_RENDER_PLAYER_NAME_TAG, String.valueOf(enabled));
        save();
    }

    public boolean isRenderArmorStandNameTag() { return renderArmorStandNameTag; }

    public void setRenderArmorStandNameTag(boolean enabled) {
        this.renderArmorStandNameTag = enabled;
        props.setProperty(KEY_RENDER_ARMOR_STAND_NAME_TAG, String.valueOf(enabled));
        save();
    }

    public boolean isRenderItemFrameNameTag() { return renderItemFrameNameTag; }

    public void setRenderItemFrameNameTag(boolean enabled) {
        this.renderItemFrameNameTag = enabled;
        props.setProperty(KEY_RENDER_ITEM_FRAME_NAME_TAG, String.valueOf(enabled));
        save();
    }

    public boolean isSkySun() { return skySun; }

    public void setSkySun(boolean enabled) {
        this.skySun = enabled;
        props.setProperty(KEY_SKY_SUN, String.valueOf(enabled));
        save();
    }

    public boolean isSkyMoon() { return skyMoon; }

    public void setSkyMoon(boolean enabled) {
        this.skyMoon = enabled;
        props.setProperty(KEY_SKY_MOON, String.valueOf(enabled));
        save();
    }

    public boolean isSkyStars() { return skyStars; }

    public void setSkyStars(boolean enabled) {
        this.skyStars = enabled;
        props.setProperty(KEY_SKY_STARS, String.valueOf(enabled));
        save();
    }

    public boolean isSkyGradient() { return skyGradient; }

    public void setSkyGradient(boolean enabled) {
        this.skyGradient = enabled;
        props.setProperty(KEY_SKY_GRADIENT, String.valueOf(enabled));
        save();
    }

    public boolean isRenderRainSnow() { return renderRainSnow; }

    public void setRenderRainSnow(boolean enabled) {
        this.renderRainSnow = enabled;
        props.setProperty(KEY_RENDER_RAIN_SNOW, String.valueOf(enabled));
        save();
    }

    public boolean isBiomeColors() { return biomeColors; }

    public void setBiomeColors(boolean enabled) {
        this.biomeColors = enabled;
        props.setProperty(KEY_BIOME_COLORS, String.valueOf(enabled));
        save();
    }

    public boolean isInstantSneak() { return instantSneak; }

    public void setInstantSneak(boolean enabled) {
        this.instantSneak = enabled;
        props.setProperty(KEY_INSTANT_SNEAK, String.valueOf(enabled));
        save();
    }

    public boolean isPreventPostShaders() { return preventPostShaders; }

    public void setPreventPostShaders(boolean enabled) {
        this.preventPostShaders = enabled;
        props.setProperty(KEY_PREVENT_POST_SHADERS, String.valueOf(enabled));
        save();
    }

    /** LOD 是否应当生效（开关打开即生效，实际可见性由视距差决定）。 */
    public boolean isLodActive() {
        return this.lodEnabled == 1;
    }

    /**
     * 实际内部渲染比例。DLSS / XeSS 超分开启时由质量档位决定；DLSS Custom 档
     * 复用 {@code render_scale}。两者都关闭时与旧行为完全一致。
     *
     * <p>XeSS 的档位比例必须落在其动态输入分辨率范围内（Quality 1.7x、
     * Balanced 2.0x、Performance 2.3x、Ultra Performance 3.0x），因此这里取
     * 59% / 50% / 44% / 34%，而不是 DLSS 的 67% / 58% / 50% / 33%。
     */
    public int getEffectiveRenderScale() {
        if (this.dlssSr == 1) {
            switch (this.dlssQuality) {
                case 0: return 100; // DLAA
                case 1: return 67;  // Quality
                case 2: return 58;  // Balanced
                case 3: return 50;  // Performance
                case 4: return 33;  // Ultra Performance
                default: return this.renderScale; // Custom
            }
        }
        if (this.xessSr == 1) {
            switch (this.xessQuality) {
                case 0: return 100; // AA
                case 1: return 59;  // Quality (1.7x)
                case 2: return 50;  // Balanced (2.0x)
                case 3: return 44;  // Performance (2.3x)
                case 4: return 34;  // Ultra Performance (3.0x)
                default: return 59;
            }
        }
        return this.renderScale;
    }

    /** DLSS-G 开启时自研插帧必须让位，避免两套帧生成同时 Present。 */
    public boolean isCustomFrameGenActive() {
        return this.frameGen == 1 && this.dlssFg != 1;
    }

    public String getNgxProjectId() { return ngxProjectId; }

    public void setNgxProjectId(String projectId) {
        this.ngxProjectId = projectId == null ? "" : projectId.trim();
        props.setProperty(KEY_NGX_PROJECT_ID, this.ngxProjectId);
        save();
    }

    private void load() {
        try {
            if (Files.exists(configPath)) {
                try (var is = Files.newInputStream(configPath)) {
                    props.load(is);
                }
                aaMode = parseInt(props.getProperty(KEY_AA_MODE, "1"), 1);
                renderScale = parseInt(props.getProperty(KEY_RENDER_SCALE, "100"), 100);
                upscaleMode = parseInt(props.getProperty(KEY_UPSCALE_MODE, "0"), 0);
                upscaleSharpness = parseInt(props.getProperty(KEY_UPSCALE_SHARPNESS, "60"), 60);
                frameGen = parseInt(props.getProperty(KEY_FRAME_GEN, "0"), 0);
                frameGenFrames = Math.max(1, Math.min(5,
                    parseInt(props.getProperty(KEY_FRAME_GEN_FRAMES, "1"), 1)));
                frameGenStrength = parseInt(props.getProperty(KEY_FRAME_GEN_STRENGTH, "50"), 50);
                ngxAppId = props.getProperty(KEY_NGX_APP_ID, "").trim();
                ngxProjectId = props.getProperty(KEY_NGX_PROJECT_ID, "").trim();
                dlssSr = parseInt(props.getProperty(KEY_DLSS_SR, "0"), 0) == 1 ? 1 : 0;
                dlssQuality = Math.max(0, Math.min(5,
                    parseInt(props.getProperty(KEY_DLSS_QUALITY, "1"), 1)));
                dlssPreset = parseInt(props.getProperty(KEY_DLSS_PRESET, "11"), 11);
                if (dlssPreset != 0 && dlssPreset != 10 && dlssPreset != 11
                    && dlssPreset != 12 && dlssPreset != 13) {
                    dlssPreset = 11;
                }
                dlssFg = parseInt(props.getProperty(KEY_DLSS_FG, "0"), 0) == 1 ? 1 : 0;
                dlssFgFrames = Math.max(1, Math.min(5,
                    parseInt(props.getProperty(KEY_DLSS_FG_FRAMES, "1"), 1)));
                xessSr = parseInt(props.getProperty(KEY_XESS_SR, "0"), 0) == 1 ? 1 : 0;
                xessQuality = Math.max(0, Math.min(4,
                    parseInt(props.getProperty(KEY_XESS_QUALITY, "1"), 1)));
                lodEnabled = parseInt(props.getProperty(KEY_LOD_ENABLED, "0"), 0) == 1 ? 1 : 0;
                lodDistance = Math.max(LOD_DISTANCE_MIN, Math.min(LOD_DISTANCE_MAX,
                    parseInt(props.getProperty(KEY_LOD_DISTANCE, "256"), 256)));
                lodQuality = Math.max(0, Math.min(2,
                    parseInt(props.getProperty(KEY_LOD_QUALITY, "1"), 1)));
                lodDebug = parseInt(props.getProperty(KEY_LOD_DEBUG, "0"), 0) == 1 ? 1 : 0;
                lodCache = parseInt(props.getProperty(KEY_LOD_CACHE, "1"), 1) == 1 ? 1 : 0;
                prof = parseInt(props.getProperty(KEY_PROF, "0"), 0) == 1 ? 1 : 0;
                hzb = parseInt(props.getProperty(KEY_HZB, "1"), 1) == 1 ? 1 : 0;
                showFps = parseInt(props.getProperty(KEY_SHOW_FPS, "1"), 1) == 1 ? 1 : 0;
                lodNearDetail = Math.max(384, Math.min(1024,
                    parseInt(props.getProperty(KEY_LOD_NEAR, "768"), 768)));
                cullLeavesCrossSpecies = loadBoolWithSysProp(KEY_CULL_LEAVES_CROSS_SPECIES, true);
                cullMangroveRoots = loadBoolWithSysProp(KEY_CULL_MANGROVE_ROOTS, true);
                tuneVanillaThreadPriorities = loadBoolWithSysProp(KEY_TUNE_VANILLA_THREAD_PRIORITIES, true);
                adaptiveUploadBudget = loadBoolWithSysProp(KEY_ADAPTIVE_UPLOAD_BUDGET, true);
                staticBeCache = loadBoolWithSysProp(KEY_STATIC_BE_CACHE, true);
                fastParticleExtract = loadBoolWithSysProp(KEY_FAST_PARTICLE_EXTRACT, true);
                guiItemStampThrottle = loadBoolWithSysProp(KEY_GUI_ITEM_STAMP_THROTTLE, true);
                reflexMode = Math.max(0, Math.min(2,
                    parseInt(props.getProperty(KEY_REFLEX_MODE, "0"), 0)));
                reflexBackend = parseInt(props.getProperty(KEY_REFLEX_BACKEND, "0"), 0) == 1 ? 1 : 0;
                reflexOffsetUs = Math.max(-2000, Math.min(2000,
                    parseInt(props.getProperty(KEY_REFLEX_OFFSET_US, "0"), 0)));
                // Wave 0A: Perf / Engine toggles
                guiItemGlintSplit = loadBoolWithSysProp(KEY_GUI_ITEM_GLINT_SPLIT, true);
                textEffectMerge = loadBoolWithSysProp(KEY_TEXT_EFFECT_MERGE, true);
                debugChartMerge = loadBoolWithSysProp(KEY_DEBUG_CHART_MERGE, true);
                fontAntiThrash = loadBoolWithSysProp(KEY_FONT_ANTI_THRASH, true);
                entityRendererCache = loadBoolWithSysProp(KEY_ENTITY_RENDERER_CACHE, true);
                beLightCache = loadBoolWithSysProp(KEY_BE_LIGHT_CACHE, true);
                entityShadowCache = loadBoolWithSysProp(KEY_ENTITY_SHADOW_CACHE, true);
                cullBoxMemo = loadBoolWithSysProp(KEY_CULL_BOX_MEMO, true);
                entityStateReuse = loadBoolWithSysProp(KEY_ENTITY_STATE_REUSE, true);
                submitPosePool = loadBoolWithSysProp(KEY_SUBMIT_POSE_POOL, true);
                idleBeTicks = loadBoolWithSysProp(KEY_IDLE_BE_TICKS, true);
                outlineScissor = loadBoolWithSysProp(KEY_OUTLINE_SCISSOR, true);
                spriteMipRelease = loadBoolWithSysProp(KEY_SPRITE_MIP_RELEASE, true);
                blockStateCacheBatch = loadBoolWithSysProp(KEY_BLOCK_STATE_CACHE_BATCH, true);
                zipPackIndex = loadBoolWithSysProp(KEY_ZIP_PACK_INDEX, true);
                vectorInterner = loadBoolWithSysProp(KEY_VECTOR_INTERNER, true);
                enclosedFluidCull = loadBoolWithSysProp(KEY_ENCLOSED_FLUID_CULL, true);
                paneCapCull = loadBoolWithSysProp(KEY_PANE_CAP_CULL, true);
                fullCubeShapeCanon = loadBoolWithSysProp(KEY_FULL_CUBE_SHAPE_CANON, true);
                cubeModelSharedVerts = loadBoolWithSysProp(KEY_CUBE_MODEL_SHARED_VERTS, true);
                weatherFarPlaneCap = loadBoolWithSysProp(KEY_WEATHER_FAR_PLANE_CAP, true);
                bufferGeometricGrowth = loadBoolWithSysProp(KEY_BUFFER_GEOMETRIC_GROWTH, true);
                opaqueBatchPipelineSort = loadBoolWithSysProp(KEY_OPAQUE_BATCH_PIPELINE_SORT, true);
                renderTypeHashLookup = loadBoolWithSysProp(KEY_RENDER_TYPE_HASH_LOOKUP, true);
                particleCornerCache = loadBoolWithSysProp(KEY_PARTICLE_CORNER_CACHE, true);
                particleLightCache = loadBoolWithSysProp(KEY_PARTICLE_LIGHT_CACHE, true);
                particleAirCollision = loadBoolWithSysProp(KEY_PARTICLE_AIR_COLLISION, true);
                particleParallelExtract = loadBoolWithSysProp(KEY_PARTICLE_PARALLEL_EXTRACT, true);
                deferredSky = loadBoolWithSysProp(KEY_DEFERRED_SKY, true);
                fancyCloudPrepass = loadBoolWithSysProp(KEY_FANCY_CLOUD_PREPASS, true);
                visSetLong = loadBoolWithSysProp(KEY_VIS_SET_LONG, true);
                frustumOctreeCache = loadBoolWithSysProp(KEY_FRUSTUM_OCTREE_CACHE, true);
                nearestPlaneQuadSort = loadBoolWithSysProp(KEY_NEAREST_PLANE_QUAD_SORT, true);
                zeroVanillaBuilderPool = loadBoolWithSysProp(KEY_ZERO_VANILLA_BUILDER_POOL, true);
                textureTickDefer = loadBoolWithSysProp(KEY_TEXTURE_TICK_DEFER, true);
                animatedSpriteOrder = loadBoolWithSysProp(KEY_ANIMATED_SPRITE_ORDER, true);
                clientLightBudget = loadBoolWithSysProp(KEY_CLIENT_LIGHT_BUDGET, true);
                occlusionProfitGate = loadBoolWithSysProp(KEY_OCCLUSION_PROFIT_GATE, false);
                backgroundVertexCopy = loadBoolWithSysProp(KEY_BACKGROUND_VERTEX_COPY, true);
                recyclePollingSkip = loadBoolWithSysProp(KEY_RECYCLE_POLLING_SKIP, true);
                terrainRgss = loadBoolWithSysProp(KEY_TERRAIN_RGSS, false);
                terrainFadeIn = loadBoolWithSysProp(KEY_TERRAIN_FADE_IN, false);
                modCompatXaero = loadBoolWithSysProp(KEY_MOD_COMPAT_XAERO, true);
                modCompatSkinLayers = loadBoolWithSysProp(KEY_MOD_COMPAT_SKIN_LAYERS, true);
                modCompatScalableLux = loadBoolWithSysProp(KEY_MOD_COMPAT_SCALABLE_LUX, true);
                modCompatLambDynLights = loadBoolWithSysProp(KEY_MOD_COMPAT_LAMB_DYN_LIGHTS, true);
                modCompatParticleCore = loadBoolWithSysProp(KEY_MOD_COMPAT_PARTICLE_CORE, true);
                // Wave 0A: Clean Extra visual toggles
                animWaterStill = loadBoolWithSysProp(KEY_ANIM_WATER_STILL, true);
                animWaterFlow = loadBoolWithSysProp(KEY_ANIM_WATER_FLOW, true);
                animLavaStill = loadBoolWithSysProp(KEY_ANIM_LAVA_STILL, true);
                animLavaFlow = loadBoolWithSysProp(KEY_ANIM_LAVA_FLOW, true);
                animFire = loadBoolWithSysProp(KEY_ANIM_FIRE, true);
                animPortal = loadBoolWithSysProp(KEY_ANIM_PORTAL, true);
                animSculk = loadBoolWithSysProp(KEY_ANIM_SCULK, true);
                animBlocksMaster = loadBoolWithSysProp(KEY_ANIM_BLOCKS_MASTER, true);
                particlesMaster = loadBoolWithSysProp(KEY_PARTICLES_MASTER, true);
                particleBlockBreak = loadBoolWithSysProp(KEY_PARTICLE_BLOCK_BREAK, true);
                particleBlockBreaking = loadBoolWithSysProp(KEY_PARTICLE_BLOCK_BREAKING, true);
                particleRainSplash = loadBoolWithSysProp(KEY_PARTICLE_RAIN_SPLASH, true);
                fogMaster = loadBoolWithSysProp(KEY_FOG_MASTER, true);
                fogOverworld = loadBoolWithSysProp(KEY_FOG_OVERWORLD, true);
                fogNether = loadBoolWithSysProp(KEY_FOG_NETHER, true);
                fogEnd = loadBoolWithSysProp(KEY_FOG_END, true);
                fogWater = loadBoolWithSysProp(KEY_FOG_WATER, true);
                fogLava = loadBoolWithSysProp(KEY_FOG_LAVA, true);
                fogPowderSnow = loadBoolWithSysProp(KEY_FOG_POWDER_SNOW, true);
                renderItemFrame = loadBoolWithSysProp(KEY_RENDER_ITEM_FRAME, true);
                renderArmorStand = loadBoolWithSysProp(KEY_RENDER_ARMOR_STAND, true);
                renderPainting = loadBoolWithSysProp(KEY_RENDER_PAINTING, true);
                renderPiston = loadBoolWithSysProp(KEY_RENDER_PISTON, true);
                renderBeaconBeam = loadBoolWithSysProp(KEY_RENDER_BEACON_BEAM, true);
                beaconBeamMaxHeight = loadIntWithSysProp(KEY_BEACON_BEAM_MAX_HEIGHT, 256, 32, 512);
                renderPlayerNameTag = loadBoolWithSysProp(KEY_RENDER_PLAYER_NAME_TAG, true);
                renderArmorStandNameTag = loadBoolWithSysProp(KEY_RENDER_ARMOR_STAND_NAME_TAG, true);
                renderItemFrameNameTag = loadBoolWithSysProp(KEY_RENDER_ITEM_FRAME_NAME_TAG, true);
                skySun = loadBoolWithSysProp(KEY_SKY_SUN, true);
                skyMoon = loadBoolWithSysProp(KEY_SKY_MOON, true);
                skyStars = loadBoolWithSysProp(KEY_SKY_STARS, true);
                skyGradient = loadBoolWithSysProp(KEY_SKY_GRADIENT, true);
                renderRainSnow = loadBoolWithSysProp(KEY_RENDER_RAIN_SNOW, true);
                biomeColors = loadBoolWithSysProp(KEY_BIOME_COLORS, true);
                instantSneak = loadBoolWithSysProp(KEY_INSTANT_SNEAK, false);
                preventPostShaders = loadBoolWithSysProp(KEY_PREVENT_POST_SHADERS, false);
                com.xgdt.dx12.dx12.Dx12RenderProf.ENABLED =
                    com.xgdt.dx12.dx12.Dx12Native.PROF || prof == 1;
                com.xgdt.dx12.dx12.Dx12FpsOverlay.enabled = showFps == 1;
                LOGGER.info("[dx12-wm] Config loaded: aa_mode={} render_scale={} upscale_mode={} frame_gen={} frame_gen_frames={} ngx={} dlss_sr={} dlss_quality={} dlss_fg={} dlss_fg_frames={} xess_sr={} xess_quality={} lod={} lod_distance={} lod_quality={} lod_cache={} hzb={}",
                    aaMode, renderScale, upscaleMode, frameGen, frameGenFrames,
                    ngxAppId.isEmpty() && ngxProjectId.isEmpty() ? "builtin" : "configured",
                    dlssSr, dlssQuality, dlssFg, dlssFgFrames, xessSr, xessQuality,
                    lodEnabled, lodDistance, lodQuality, lodCache, hzb);
                LOGGER.info("[dx12-wm] LOD 近圈精度半径={} 方块", lodNearDetail);
            } else {
                LOGGER.info("[dx12-wm] No config file found, using defaults");
                props.setProperty(KEY_AA_MODE, String.valueOf(aaMode));
                props.setProperty(KEY_RENDER_SCALE, String.valueOf(renderScale));
                props.setProperty(KEY_UPSCALE_MODE, String.valueOf(upscaleMode));
                props.setProperty(KEY_UPSCALE_SHARPNESS, String.valueOf(upscaleSharpness));
                props.setProperty(KEY_FRAME_GEN, String.valueOf(frameGen));
                props.setProperty(KEY_FRAME_GEN_FRAMES, String.valueOf(frameGenFrames));
                props.setProperty(KEY_FRAME_GEN_STRENGTH, String.valueOf(frameGenStrength));
                // 空值也写进文件，方便用户按名字找到并填写 App ID。
                props.setProperty(KEY_NGX_APP_ID, "");
                props.setProperty(KEY_NGX_PROJECT_ID, "");
                props.setProperty(KEY_DLSS_SR, String.valueOf(dlssSr));
                props.setProperty(KEY_DLSS_QUALITY, String.valueOf(dlssQuality));
                props.setProperty(KEY_DLSS_PRESET, String.valueOf(dlssPreset));
                props.setProperty(KEY_DLSS_FG, String.valueOf(dlssFg));
                props.setProperty(KEY_DLSS_FG_FRAMES, String.valueOf(dlssFgFrames));
                props.setProperty(KEY_XESS_SR, String.valueOf(xessSr));
                props.setProperty(KEY_XESS_QUALITY, String.valueOf(xessQuality));
                props.setProperty(KEY_LOD_ENABLED, String.valueOf(lodEnabled));
                props.setProperty(KEY_LOD_DISTANCE, String.valueOf(lodDistance));
                props.setProperty(KEY_LOD_QUALITY, String.valueOf(lodQuality));
                props.setProperty(KEY_LOD_CACHE, String.valueOf(lodCache));
                props.setProperty(KEY_SHOW_FPS, String.valueOf(showFps));
                props.setProperty(KEY_CULL_LEAVES_CROSS_SPECIES, String.valueOf(cullLeavesCrossSpecies));
                props.setProperty(KEY_CULL_MANGROVE_ROOTS, String.valueOf(cullMangroveRoots));
                props.setProperty(KEY_TUNE_VANILLA_THREAD_PRIORITIES, String.valueOf(tuneVanillaThreadPriorities));
                props.setProperty(KEY_ADAPTIVE_UPLOAD_BUDGET, String.valueOf(adaptiveUploadBudget));
                props.setProperty(KEY_STATIC_BE_CACHE, String.valueOf(staticBeCache));
                props.setProperty(KEY_FAST_PARTICLE_EXTRACT, String.valueOf(fastParticleExtract));
                props.setProperty(KEY_GUI_ITEM_STAMP_THROTTLE, String.valueOf(guiItemStampThrottle));
                props.setProperty(KEY_REFLEX_MODE, String.valueOf(reflexMode));
                props.setProperty(KEY_REFLEX_BACKEND, String.valueOf(reflexBackend));
                props.setProperty(KEY_REFLEX_OFFSET_US, String.valueOf(reflexOffsetUs));
                // Wave 0A: Perf / Engine toggles
                props.setProperty(KEY_GUI_ITEM_GLINT_SPLIT, String.valueOf(guiItemGlintSplit));
                props.setProperty(KEY_TEXT_EFFECT_MERGE, String.valueOf(textEffectMerge));
                props.setProperty(KEY_DEBUG_CHART_MERGE, String.valueOf(debugChartMerge));
                props.setProperty(KEY_FONT_ANTI_THRASH, String.valueOf(fontAntiThrash));
                props.setProperty(KEY_ENTITY_RENDERER_CACHE, String.valueOf(entityRendererCache));
                props.setProperty(KEY_BE_LIGHT_CACHE, String.valueOf(beLightCache));
                props.setProperty(KEY_ENTITY_SHADOW_CACHE, String.valueOf(entityShadowCache));
                props.setProperty(KEY_CULL_BOX_MEMO, String.valueOf(cullBoxMemo));
                props.setProperty(KEY_ENTITY_STATE_REUSE, String.valueOf(entityStateReuse));
                props.setProperty(KEY_SUBMIT_POSE_POOL, String.valueOf(submitPosePool));
                props.setProperty(KEY_IDLE_BE_TICKS, String.valueOf(idleBeTicks));
                props.setProperty(KEY_OUTLINE_SCISSOR, String.valueOf(outlineScissor));
                props.setProperty(KEY_SPRITE_MIP_RELEASE, String.valueOf(spriteMipRelease));
                props.setProperty(KEY_BLOCK_STATE_CACHE_BATCH, String.valueOf(blockStateCacheBatch));
                props.setProperty(KEY_ZIP_PACK_INDEX, String.valueOf(zipPackIndex));
                props.setProperty(KEY_VECTOR_INTERNER, String.valueOf(vectorInterner));
                props.setProperty(KEY_ENCLOSED_FLUID_CULL, String.valueOf(enclosedFluidCull));
                props.setProperty(KEY_PANE_CAP_CULL, String.valueOf(paneCapCull));
                props.setProperty(KEY_FULL_CUBE_SHAPE_CANON, String.valueOf(fullCubeShapeCanon));
                props.setProperty(KEY_CUBE_MODEL_SHARED_VERTS, String.valueOf(cubeModelSharedVerts));
                props.setProperty(KEY_WEATHER_FAR_PLANE_CAP, String.valueOf(weatherFarPlaneCap));
                props.setProperty(KEY_BUFFER_GEOMETRIC_GROWTH, String.valueOf(bufferGeometricGrowth));
                props.setProperty(KEY_OPAQUE_BATCH_PIPELINE_SORT, String.valueOf(opaqueBatchPipelineSort));
                props.setProperty(KEY_RENDER_TYPE_HASH_LOOKUP, String.valueOf(renderTypeHashLookup));
                props.setProperty(KEY_PARTICLE_CORNER_CACHE, String.valueOf(particleCornerCache));
                props.setProperty(KEY_PARTICLE_LIGHT_CACHE, String.valueOf(particleLightCache));
                props.setProperty(KEY_PARTICLE_AIR_COLLISION, String.valueOf(particleAirCollision));
                props.setProperty(KEY_PARTICLE_PARALLEL_EXTRACT, String.valueOf(particleParallelExtract));
                props.setProperty(KEY_DEFERRED_SKY, String.valueOf(deferredSky));
                props.setProperty(KEY_FANCY_CLOUD_PREPASS, String.valueOf(fancyCloudPrepass));
                props.setProperty(KEY_VIS_SET_LONG, String.valueOf(visSetLong));
                props.setProperty(KEY_FRUSTUM_OCTREE_CACHE, String.valueOf(frustumOctreeCache));
                props.setProperty(KEY_NEAREST_PLANE_QUAD_SORT, String.valueOf(nearestPlaneQuadSort));
                props.setProperty(KEY_ZERO_VANILLA_BUILDER_POOL, String.valueOf(zeroVanillaBuilderPool));
                props.setProperty(KEY_TEXTURE_TICK_DEFER, String.valueOf(textureTickDefer));
                props.setProperty(KEY_ANIMATED_SPRITE_ORDER, String.valueOf(animatedSpriteOrder));
                props.setProperty(KEY_CLIENT_LIGHT_BUDGET, String.valueOf(clientLightBudget));
                props.setProperty(KEY_OCCLUSION_PROFIT_GATE, String.valueOf(occlusionProfitGate));
                props.setProperty(KEY_BACKGROUND_VERTEX_COPY, String.valueOf(backgroundVertexCopy));
                props.setProperty(KEY_RECYCLE_POLLING_SKIP, String.valueOf(recyclePollingSkip));
                props.setProperty(KEY_TERRAIN_RGSS, String.valueOf(terrainRgss));
                props.setProperty(KEY_TERRAIN_FADE_IN, String.valueOf(terrainFadeIn));
                props.setProperty(KEY_MOD_COMPAT_XAERO, String.valueOf(modCompatXaero));
                props.setProperty(KEY_MOD_COMPAT_SKIN_LAYERS, String.valueOf(modCompatSkinLayers));
                props.setProperty(KEY_MOD_COMPAT_SCALABLE_LUX, String.valueOf(modCompatScalableLux));
                props.setProperty(KEY_MOD_COMPAT_LAMB_DYN_LIGHTS, String.valueOf(modCompatLambDynLights));
                props.setProperty(KEY_MOD_COMPAT_PARTICLE_CORE, String.valueOf(modCompatParticleCore));
                // Wave 0A: Clean Extra visual toggles
                props.setProperty(KEY_ANIM_WATER_STILL, String.valueOf(animWaterStill));
                props.setProperty(KEY_ANIM_WATER_FLOW, String.valueOf(animWaterFlow));
                props.setProperty(KEY_ANIM_LAVA_STILL, String.valueOf(animLavaStill));
                props.setProperty(KEY_ANIM_LAVA_FLOW, String.valueOf(animLavaFlow));
                props.setProperty(KEY_ANIM_FIRE, String.valueOf(animFire));
                props.setProperty(KEY_ANIM_PORTAL, String.valueOf(animPortal));
                props.setProperty(KEY_ANIM_SCULK, String.valueOf(animSculk));
                props.setProperty(KEY_ANIM_BLOCKS_MASTER, String.valueOf(animBlocksMaster));
                props.setProperty(KEY_PARTICLES_MASTER, String.valueOf(particlesMaster));
                props.setProperty(KEY_PARTICLE_BLOCK_BREAK, String.valueOf(particleBlockBreak));
                props.setProperty(KEY_PARTICLE_BLOCK_BREAKING, String.valueOf(particleBlockBreaking));
                props.setProperty(KEY_PARTICLE_RAIN_SPLASH, String.valueOf(particleRainSplash));
                props.setProperty(KEY_FOG_MASTER, String.valueOf(fogMaster));
                props.setProperty(KEY_FOG_OVERWORLD, String.valueOf(fogOverworld));
                props.setProperty(KEY_FOG_NETHER, String.valueOf(fogNether));
                props.setProperty(KEY_FOG_END, String.valueOf(fogEnd));
                props.setProperty(KEY_FOG_WATER, String.valueOf(fogWater));
                props.setProperty(KEY_FOG_LAVA, String.valueOf(fogLava));
                props.setProperty(KEY_FOG_POWDER_SNOW, String.valueOf(fogPowderSnow));
                props.setProperty(KEY_RENDER_ITEM_FRAME, String.valueOf(renderItemFrame));
                props.setProperty(KEY_RENDER_ARMOR_STAND, String.valueOf(renderArmorStand));
                props.setProperty(KEY_RENDER_PAINTING, String.valueOf(renderPainting));
                props.setProperty(KEY_RENDER_PISTON, String.valueOf(renderPiston));
                props.setProperty(KEY_RENDER_BEACON_BEAM, String.valueOf(renderBeaconBeam));
                props.setProperty(KEY_BEACON_BEAM_MAX_HEIGHT, String.valueOf(beaconBeamMaxHeight));
                props.setProperty(KEY_RENDER_PLAYER_NAME_TAG, String.valueOf(renderPlayerNameTag));
                props.setProperty(KEY_RENDER_ARMOR_STAND_NAME_TAG, String.valueOf(renderArmorStandNameTag));
                props.setProperty(KEY_RENDER_ITEM_FRAME_NAME_TAG, String.valueOf(renderItemFrameNameTag));
                props.setProperty(KEY_SKY_SUN, String.valueOf(skySun));
                props.setProperty(KEY_SKY_MOON, String.valueOf(skyMoon));
                props.setProperty(KEY_SKY_STARS, String.valueOf(skyStars));
                props.setProperty(KEY_SKY_GRADIENT, String.valueOf(skyGradient));
                props.setProperty(KEY_RENDER_RAIN_SNOW, String.valueOf(renderRainSnow));
                props.setProperty(KEY_BIOME_COLORS, String.valueOf(biomeColors));
                props.setProperty(KEY_INSTANT_SNEAK, String.valueOf(instantSneak));
                props.setProperty(KEY_PREVENT_POST_SHADERS, String.valueOf(preventPostShaders));
                cullLeavesCrossSpecies = loadBoolSysPropOverride(KEY_CULL_LEAVES_CROSS_SPECIES, cullLeavesCrossSpecies);
                cullMangroveRoots = loadBoolSysPropOverride(KEY_CULL_MANGROVE_ROOTS, cullMangroveRoots);
                tuneVanillaThreadPriorities = loadBoolSysPropOverride(KEY_TUNE_VANILLA_THREAD_PRIORITIES, tuneVanillaThreadPriorities);
                adaptiveUploadBudget = loadBoolSysPropOverride(KEY_ADAPTIVE_UPLOAD_BUDGET, adaptiveUploadBudget);
                staticBeCache = loadBoolSysPropOverride(KEY_STATIC_BE_CACHE, staticBeCache);
                fastParticleExtract = loadBoolSysPropOverride(KEY_FAST_PARTICLE_EXTRACT, fastParticleExtract);
                guiItemStampThrottle = loadBoolSysPropOverride(KEY_GUI_ITEM_STAMP_THROTTLE, guiItemStampThrottle);
                guiItemGlintSplit = loadBoolSysPropOverride(KEY_GUI_ITEM_GLINT_SPLIT, guiItemGlintSplit);
                textEffectMerge = loadBoolSysPropOverride(KEY_TEXT_EFFECT_MERGE, textEffectMerge);
                debugChartMerge = loadBoolSysPropOverride(KEY_DEBUG_CHART_MERGE, debugChartMerge);
                fontAntiThrash = loadBoolSysPropOverride(KEY_FONT_ANTI_THRASH, fontAntiThrash);
                entityRendererCache = loadBoolSysPropOverride(KEY_ENTITY_RENDERER_CACHE, entityRendererCache);
                beLightCache = loadBoolSysPropOverride(KEY_BE_LIGHT_CACHE, beLightCache);
                entityShadowCache = loadBoolSysPropOverride(KEY_ENTITY_SHADOW_CACHE, entityShadowCache);
                cullBoxMemo = loadBoolSysPropOverride(KEY_CULL_BOX_MEMO, cullBoxMemo);
                entityStateReuse = loadBoolSysPropOverride(KEY_ENTITY_STATE_REUSE, entityStateReuse);
                submitPosePool = loadBoolSysPropOverride(KEY_SUBMIT_POSE_POOL, submitPosePool);
                idleBeTicks = loadBoolSysPropOverride(KEY_IDLE_BE_TICKS, idleBeTicks);
                outlineScissor = loadBoolSysPropOverride(KEY_OUTLINE_SCISSOR, outlineScissor);
                spriteMipRelease = loadBoolSysPropOverride(KEY_SPRITE_MIP_RELEASE, spriteMipRelease);
                blockStateCacheBatch = loadBoolSysPropOverride(KEY_BLOCK_STATE_CACHE_BATCH, blockStateCacheBatch);
                zipPackIndex = loadBoolSysPropOverride(KEY_ZIP_PACK_INDEX, zipPackIndex);
                vectorInterner = loadBoolSysPropOverride(KEY_VECTOR_INTERNER, vectorInterner);
                enclosedFluidCull = loadBoolSysPropOverride(KEY_ENCLOSED_FLUID_CULL, enclosedFluidCull);
                paneCapCull = loadBoolSysPropOverride(KEY_PANE_CAP_CULL, paneCapCull);
                fullCubeShapeCanon = loadBoolSysPropOverride(KEY_FULL_CUBE_SHAPE_CANON, fullCubeShapeCanon);
                cubeModelSharedVerts = loadBoolSysPropOverride(KEY_CUBE_MODEL_SHARED_VERTS, cubeModelSharedVerts);
                weatherFarPlaneCap = loadBoolSysPropOverride(KEY_WEATHER_FAR_PLANE_CAP, weatherFarPlaneCap);
                bufferGeometricGrowth = loadBoolSysPropOverride(KEY_BUFFER_GEOMETRIC_GROWTH, bufferGeometricGrowth);
                opaqueBatchPipelineSort = loadBoolSysPropOverride(KEY_OPAQUE_BATCH_PIPELINE_SORT, opaqueBatchPipelineSort);
                renderTypeHashLookup = loadBoolSysPropOverride(KEY_RENDER_TYPE_HASH_LOOKUP, renderTypeHashLookup);
                particleCornerCache = loadBoolSysPropOverride(KEY_PARTICLE_CORNER_CACHE, particleCornerCache);
                particleLightCache = loadBoolSysPropOverride(KEY_PARTICLE_LIGHT_CACHE, particleLightCache);
                particleAirCollision = loadBoolSysPropOverride(KEY_PARTICLE_AIR_COLLISION, particleAirCollision);
                particleParallelExtract = loadBoolSysPropOverride(KEY_PARTICLE_PARALLEL_EXTRACT, particleParallelExtract);
                deferredSky = loadBoolSysPropOverride(KEY_DEFERRED_SKY, deferredSky);
                fancyCloudPrepass = loadBoolSysPropOverride(KEY_FANCY_CLOUD_PREPASS, fancyCloudPrepass);
                visSetLong = loadBoolSysPropOverride(KEY_VIS_SET_LONG, visSetLong);
                frustumOctreeCache = loadBoolSysPropOverride(KEY_FRUSTUM_OCTREE_CACHE, frustumOctreeCache);
                nearestPlaneQuadSort = loadBoolSysPropOverride(KEY_NEAREST_PLANE_QUAD_SORT, nearestPlaneQuadSort);
                zeroVanillaBuilderPool = loadBoolSysPropOverride(KEY_ZERO_VANILLA_BUILDER_POOL, zeroVanillaBuilderPool);
                textureTickDefer = loadBoolSysPropOverride(KEY_TEXTURE_TICK_DEFER, textureTickDefer);
                animatedSpriteOrder = loadBoolSysPropOverride(KEY_ANIMATED_SPRITE_ORDER, animatedSpriteOrder);
                clientLightBudget = loadBoolSysPropOverride(KEY_CLIENT_LIGHT_BUDGET, clientLightBudget);
                occlusionProfitGate = loadBoolSysPropOverride(KEY_OCCLUSION_PROFIT_GATE, occlusionProfitGate);
                backgroundVertexCopy = loadBoolSysPropOverride(KEY_BACKGROUND_VERTEX_COPY, backgroundVertexCopy);
                recyclePollingSkip = loadBoolSysPropOverride(KEY_RECYCLE_POLLING_SKIP, recyclePollingSkip);
                terrainRgss = loadBoolSysPropOverride(KEY_TERRAIN_RGSS, terrainRgss);
                terrainFadeIn = loadBoolSysPropOverride(KEY_TERRAIN_FADE_IN, terrainFadeIn);
                modCompatXaero = loadBoolSysPropOverride(KEY_MOD_COMPAT_XAERO, modCompatXaero);
                modCompatSkinLayers = loadBoolSysPropOverride(KEY_MOD_COMPAT_SKIN_LAYERS, modCompatSkinLayers);
                modCompatScalableLux = loadBoolSysPropOverride(KEY_MOD_COMPAT_SCALABLE_LUX, modCompatScalableLux);
                modCompatLambDynLights = loadBoolSysPropOverride(KEY_MOD_COMPAT_LAMB_DYN_LIGHTS, modCompatLambDynLights);
                modCompatParticleCore = loadBoolSysPropOverride(KEY_MOD_COMPAT_PARTICLE_CORE, modCompatParticleCore);
                animWaterStill = loadBoolSysPropOverride(KEY_ANIM_WATER_STILL, animWaterStill);
                animWaterFlow = loadBoolSysPropOverride(KEY_ANIM_WATER_FLOW, animWaterFlow);
                animLavaStill = loadBoolSysPropOverride(KEY_ANIM_LAVA_STILL, animLavaStill);
                animLavaFlow = loadBoolSysPropOverride(KEY_ANIM_LAVA_FLOW, animLavaFlow);
                animFire = loadBoolSysPropOverride(KEY_ANIM_FIRE, animFire);
                animPortal = loadBoolSysPropOverride(KEY_ANIM_PORTAL, animPortal);
                animSculk = loadBoolSysPropOverride(KEY_ANIM_SCULK, animSculk);
                animBlocksMaster = loadBoolSysPropOverride(KEY_ANIM_BLOCKS_MASTER, animBlocksMaster);
                particlesMaster = loadBoolSysPropOverride(KEY_PARTICLES_MASTER, particlesMaster);
                particleBlockBreak = loadBoolSysPropOverride(KEY_PARTICLE_BLOCK_BREAK, particleBlockBreak);
                particleBlockBreaking = loadBoolSysPropOverride(KEY_PARTICLE_BLOCK_BREAKING, particleBlockBreaking);
                particleRainSplash = loadBoolSysPropOverride(KEY_PARTICLE_RAIN_SPLASH, particleRainSplash);
                fogMaster = loadBoolSysPropOverride(KEY_FOG_MASTER, fogMaster);
                fogOverworld = loadBoolSysPropOverride(KEY_FOG_OVERWORLD, fogOverworld);
                fogNether = loadBoolSysPropOverride(KEY_FOG_NETHER, fogNether);
                fogEnd = loadBoolSysPropOverride(KEY_FOG_END, fogEnd);
                fogWater = loadBoolSysPropOverride(KEY_FOG_WATER, fogWater);
                fogLava = loadBoolSysPropOverride(KEY_FOG_LAVA, fogLava);
                fogPowderSnow = loadBoolSysPropOverride(KEY_FOG_POWDER_SNOW, fogPowderSnow);
                renderItemFrame = loadBoolSysPropOverride(KEY_RENDER_ITEM_FRAME, renderItemFrame);
                renderArmorStand = loadBoolSysPropOverride(KEY_RENDER_ARMOR_STAND, renderArmorStand);
                renderPainting = loadBoolSysPropOverride(KEY_RENDER_PAINTING, renderPainting);
                renderPiston = loadBoolSysPropOverride(KEY_RENDER_PISTON, renderPiston);
                renderBeaconBeam = loadBoolSysPropOverride(KEY_RENDER_BEACON_BEAM, renderBeaconBeam);
                beaconBeamMaxHeight = loadIntSysPropOverride(KEY_BEACON_BEAM_MAX_HEIGHT, beaconBeamMaxHeight, 32, 512);
                renderPlayerNameTag = loadBoolSysPropOverride(KEY_RENDER_PLAYER_NAME_TAG, renderPlayerNameTag);
                renderArmorStandNameTag = loadBoolSysPropOverride(KEY_RENDER_ARMOR_STAND_NAME_TAG, renderArmorStandNameTag);
                renderItemFrameNameTag = loadBoolSysPropOverride(KEY_RENDER_ITEM_FRAME_NAME_TAG, renderItemFrameNameTag);
                skySun = loadBoolSysPropOverride(KEY_SKY_SUN, skySun);
                skyMoon = loadBoolSysPropOverride(KEY_SKY_MOON, skyMoon);
                skyStars = loadBoolSysPropOverride(KEY_SKY_STARS, skyStars);
                skyGradient = loadBoolSysPropOverride(KEY_SKY_GRADIENT, skyGradient);
                renderRainSnow = loadBoolSysPropOverride(KEY_RENDER_RAIN_SNOW, renderRainSnow);
                biomeColors = loadBoolSysPropOverride(KEY_BIOME_COLORS, biomeColors);
                instantSneak = loadBoolSysPropOverride(KEY_INSTANT_SNEAK, instantSneak);
                preventPostShaders = loadBoolSysPropOverride(KEY_PREVENT_POST_SHADERS, preventPostShaders);
                com.xgdt.dx12.dx12.Dx12FpsOverlay.enabled = showFps == 1;
                save(); // save defaults
            }
        } catch (Exception e) {
            LOGGER.warn("[dx12-wm] Failed to load config: {}", e.getMessage());
        }
    }

    private void save() {
        try {
            Files.createDirectories(configPath.getParent());
            try (var os = Files.newOutputStream(configPath)) {
                props.store(os, "GL4DX12 Mod Configuration");
            }
        } catch (Exception e) {
            LOGGER.warn("[dx12-wm] Failed to save config: {}", e.getMessage());
        }
    }

    private static int parseInt(String val, int def) {
        try { return Integer.parseInt(val); } catch (NumberFormatException e) { return def; }
    }

    private int loadIntWithSysProp(String key, int def, int min, int max) {
        int val = clamp(parseInt(props.getProperty(key), def), min, max);
        return loadIntSysPropOverride(key, val, min, max);
    }

    private static int loadIntSysPropOverride(String key, int fallback, int min, int max) {
        String raw = System.getProperty("dx12." + key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return clamp(parseInt(raw.trim(), fallback), min, max);
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private boolean loadBoolWithSysProp(String key, boolean def) {
        boolean val = parseBool(props.getProperty(key), def);
        return loadBoolSysPropOverride(key, val);
    }

    private static boolean loadBoolSysPropOverride(String key, boolean fallback) {
        return parseBool(System.getProperty("dx12." + key), fallback);
    }

    private static boolean parseBool(String val, boolean def) {
        if (val == null || val.isBlank()) {
            return def;
        }
        String s = val.trim().toLowerCase(java.util.Locale.ROOT);
        if ("true".equals(s) || "1".equals(s)) {
            return true;
        }
        if ("false".equals(s) || "0".equals(s)) {
            return false;
        }
        return def;
    }
}
