package com.xgdt.dx12.config;

/**
 * Display, anti-aliasing, upscaling, frame generation, NGX/DLSS, and XeSS settings.
 */
final class Dx12ConfigDisplay {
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

    private final Dx12ConfigStore store;

    private int aaMode = 1; // default: FXAA
    /** 内部渲染分辨率百分比（50..100）。100 = 原生分辨率。 */
    private int renderScale = 100;
    /** 上采样滤镜：0 = 双线性，1 = CAS 锐化，2 = FSR 1.0 (EASU+RCAS)。 */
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

    Dx12ConfigDisplay(Dx12ConfigStore store) {
        this.store = store;
    }

    int getAaMode() { return aaMode; }
    void setAaMode(int mode) { this.aaMode = mode; store.setInt(KEY_AA_MODE, mode); }

    int getRenderScale() { return renderScale; }
    void setRenderScale(int scale) {
        this.renderScale = Math.max(50, Math.min(100, scale));
        store.setInt(KEY_RENDER_SCALE, this.renderScale);
    }

    int getUpscaleMode() { return upscaleMode; }
    void setUpscaleMode(int mode) {
        this.upscaleMode = mode == 2 ? 2 : (mode == 1 ? 1 : 0);
        store.setInt(KEY_UPSCALE_MODE, this.upscaleMode);
    }

    int getUpscaleSharpness() { return upscaleSharpness; }
    void setUpscaleSharpness(int sharpness) {
        this.upscaleSharpness = Math.max(0, Math.min(100, sharpness));
        store.setInt(KEY_UPSCALE_SHARPNESS, this.upscaleSharpness);
    }

    int getFrameGen() { return frameGen; }
    void setFrameGen(int enabled) {
        this.frameGen = enabled == 1 ? 1 : 0;
        store.setInt(KEY_FRAME_GEN, this.frameGen);
    }

    int getFrameGenFrames() { return frameGenFrames; }
    void setFrameGenFrames(int frames) {
        this.frameGenFrames = Math.max(1, Math.min(5, frames));
        store.setInt(KEY_FRAME_GEN_FRAMES, this.frameGenFrames);
    }

    int getFrameGenStrength() { return frameGenStrength; }
    void setFrameGenStrength(int strength) {
        this.frameGenStrength = Math.max(0, Math.min(100, strength));
        store.setInt(KEY_FRAME_GEN_STRENGTH, this.frameGenStrength);
    }

    String getNgxAppId() { return ngxAppId; }
    void setNgxAppId(String appId) {
        this.ngxAppId = appId == null ? "" : appId.trim();
        store.setProp(KEY_NGX_APP_ID, this.ngxAppId);
    }

    String getNgxProjectId() { return ngxProjectId; }
    void setNgxProjectId(String projectId) {
        this.ngxProjectId = projectId == null ? "" : projectId.trim();
        store.setProp(KEY_NGX_PROJECT_ID, this.ngxProjectId);
    }

    int getDlssSr() { return dlssSr; }
    void setDlssSr(int enabled) {
        this.dlssSr = enabled == 1 ? 1 : 0;
        store.setInt(KEY_DLSS_SR, this.dlssSr);
    }

    int getDlssQuality() { return dlssQuality; }
    void setDlssQuality(int quality) {
        this.dlssQuality = Math.max(0, Math.min(5, quality));
        store.setInt(KEY_DLSS_QUALITY, this.dlssQuality);
    }

    int getDlssPreset() { return dlssPreset; }
    void setDlssPreset(int preset) {
        // 只接受 NGX 当前支持的预设值；其他值回落到 K。
        if (preset != 0 && preset != 10 && preset != 11 && preset != 12 && preset != 13) {
            preset = 11;
        }
        this.dlssPreset = preset;
        store.setInt(KEY_DLSS_PRESET, this.dlssPreset);
    }

    int getDlssFg() { return dlssFg; }
    void setDlssFg(int enabled) {
        this.dlssFg = enabled == 1 ? 1 : 0;
        store.setInt(KEY_DLSS_FG, this.dlssFg);
    }

    int getDlssFgFrames() { return dlssFgFrames; }
    void setDlssFgFrames(int frames) {
        this.dlssFgFrames = Math.max(1, Math.min(5, frames));
        store.setInt(KEY_DLSS_FG_FRAMES, this.dlssFgFrames);
    }

    int getXessSr() { return xessSr; }
    void setXessSr(int enabled) {
        this.xessSr = enabled == 1 ? 1 : 0;
        store.setInt(KEY_XESS_SR, this.xessSr);
    }

    int getXessQuality() { return xessQuality; }
    void setXessQuality(int quality) {
        this.xessQuality = Math.max(0, Math.min(4, quality));
        store.setInt(KEY_XESS_QUALITY, this.xessQuality);
    }

    /**
     * 实际内部渲染比例。DLSS / XeSS 超分开启时由质量档位决定；DLSS Custom 档
     * 复用 {@code render_scale}。两者都关闭时与旧行为完全一致。
     *
     * <p>XeSS 的档位比例必须落在其动态输入分辨率范围内（Quality 1.7x、
     * Balanced 2.0x、Performance 2.3x、Ultra Performance 3.0x），因此这里取
     * 59% / 50% / 44% / 34%，而不是 DLSS 的 67% / 58% / 50% / 33%。
     */
    int getEffectiveRenderScale() {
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
    boolean isCustomFrameGenActive() {
        return this.frameGen == 1 && this.dlssFg != 1;
    }

    void loadFromProps() {
        aaMode = store.getInt(KEY_AA_MODE, "1", 1);
        renderScale = store.getInt(KEY_RENDER_SCALE, "100", 100);
        upscaleMode = store.getInt(KEY_UPSCALE_MODE, "0", 0);
        upscaleSharpness = store.getInt(KEY_UPSCALE_SHARPNESS, "60", 60);
        frameGen = store.getInt(KEY_FRAME_GEN, "0", 0);
        frameGenFrames = Math.max(1, Math.min(5, store.getInt(KEY_FRAME_GEN_FRAMES, "1", 1)));
        frameGenStrength = store.getInt(KEY_FRAME_GEN_STRENGTH, "50", 50);
        ngxAppId = store.getString(KEY_NGX_APP_ID, "");
        ngxProjectId = store.getString(KEY_NGX_PROJECT_ID, "");
        dlssSr = store.getInt(KEY_DLSS_SR, "0", 0) == 1 ? 1 : 0;
        dlssQuality = Math.max(0, Math.min(5, store.getInt(KEY_DLSS_QUALITY, "1", 1)));
        dlssPreset = store.getInt(KEY_DLSS_PRESET, "11", 11);
        if (dlssPreset != 0 && dlssPreset != 10 && dlssPreset != 11
            && dlssPreset != 12 && dlssPreset != 13) {
            dlssPreset = 11;
        }
        dlssFg = store.getInt(KEY_DLSS_FG, "0", 0) == 1 ? 1 : 0;
        dlssFgFrames = Math.max(1, Math.min(5, store.getInt(KEY_DLSS_FG_FRAMES, "1", 1)));
        xessSr = store.getInt(KEY_XESS_SR, "0", 0) == 1 ? 1 : 0;
        xessQuality = Math.max(0, Math.min(4, store.getInt(KEY_XESS_QUALITY, "1", 1)));
    }

    void initDefaults() {
        store.putDefault(KEY_AA_MODE, aaMode);
        store.putDefault(KEY_RENDER_SCALE, renderScale);
        store.putDefault(KEY_UPSCALE_MODE, upscaleMode);
        store.putDefault(KEY_UPSCALE_SHARPNESS, upscaleSharpness);
        store.putDefault(KEY_FRAME_GEN, frameGen);
        store.putDefault(KEY_FRAME_GEN_FRAMES, frameGenFrames);
        store.putDefault(KEY_FRAME_GEN_STRENGTH, frameGenStrength);
        // 空值也写进文件，方便用户按名字找到并填写 App ID。
        store.putDefault(KEY_NGX_APP_ID, "");
        store.putDefault(KEY_NGX_PROJECT_ID, "");
        store.putDefault(KEY_DLSS_SR, dlssSr);
        store.putDefault(KEY_DLSS_QUALITY, dlssQuality);
        store.putDefault(KEY_DLSS_PRESET, dlssPreset);
        store.putDefault(KEY_DLSS_FG, dlssFg);
        store.putDefault(KEY_DLSS_FG_FRAMES, dlssFgFrames);
        store.putDefault(KEY_XESS_SR, xessSr);
        store.putDefault(KEY_XESS_QUALITY, xessQuality);
    }
}
