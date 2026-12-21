package com.xgdt.dx12.dx12;

import com.mojang.blaze3d.GLFWErrorCapture;
import com.mojang.blaze3d.shaders.GpuDebugOptions;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.BackendCreationException;
import com.mojang.blaze3d.systems.GpuBackend;
import com.mojang.blaze3d.systems.GpuDevice;
import com.xgdt.dx12.config.Dx12Config;
import java.util.Locale;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Direct3D 12 {@link GpuBackend} implementation.
 *
 * Mirrors {@code com.mojang.blaze3d.vulkan.VulkanBackend}'s contract:
 * <ul>
 *   <li>{@link #setWindowHints()} runs inside GLFW's error scope before the
 *       window is created (no hints needed for DX12).</li>
 *   <li>{@link #handleWindowCreationErrors} is only called when
 *       {@code glfwCreateWindow} returns 0.</li>
 *   <li>{@link #createDevice} is called once the window exists; it runs the
 *       full D3D12 self-test chain and, when it passes, returns a live
 *       {@link Dx12Device} that drives the vanilla render flow (P6+).</li>
 * </ul>
 */
@Environment(EnvType.CLIENT)
public class Dx12Backend implements GpuBackend {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx12");
    private static volatile boolean reflexActive;

    public static boolean isReflexActive() {
        return reflexActive;
    }

    @Override
    public String getName() {
        return "DX12";
    }

    @Override
    public void setWindowHints() {
        // DX12 needs no GLFW window hints (Vulkan sets NO_API; GL sets its context hints).
    }

    @Override
    public void handleWindowCreationErrors(GLFWErrorCapture.Error error) throws BackendCreationException {
        if (error != null) {
            throw new BackendCreationException(
                String.format(Locale.ROOT, "GLFW_ERROR: 0x%X", error.error()),
                BackendCreationException.Reason.GLFW_ERROR);
        }
        throw new BackendCreationException(
            "Failed to create window for DX12", BackendCreationException.Reason.GLFW_ERROR);
    }

    @Override
    public GpuDevice createDevice(long window, ShaderSource defaultShaderSource,
        GpuDebugOptions debugOptions, Runnable criticalShaderLoader) throws BackendCreationException {
        // P6: createDevice returns a real, live GpuDevice. The game then drives
        // the full vanilla render flow through our backend (RenderSystem
        // initRenderer, surface, per-frame render passes, present) with no
        // GL/Vulkan fallback. Self-tests run against the live device; only a
        // failure closes it and rethrows so the game can fall back.
        try {
            Dx12Device device = new Dx12Device(defaultShaderSource);
            try {
                BackendSelfTest.selfTestJavaResources(device);
                BackendSelfTest.selfTestCommandLayer(device);
                BackendSelfTest.selfTestPipelines(device);
                BackendSelfTest.selfTestSurface(device, window);
            } catch (Throwable t) {
                device.close();
                throw t;
            }
            // P6 诊断：自测阶段用嵌入 GLSL 填充了 pipeline cache，且 DIAG 绿色覆盖已生效。
            // 必须在返回给游戏前清除，否则 getOrCompilePipeline 会命中自测缓存条目，
            // 导致真实游戏 shader 从未被编译，屏幕显示的是自测阶段的嵌入 shader 输出（紫色）。
            device.clearPipelineCache();
            // 设备就绪后把配置里的上采样参数推送到原生 blit 管线。
            pushUpscaleParams();
            // 同上，把帧生成参数推送到原生渲染线程。
            pushFrameGenParams();
            // NGX（DLSS）：有 App ID 才会真正初始化，否则原生侧只记一条日志。
            pushNgxConfig();
            // DLSS 超分/帧生成配置（必须在 NGX 初始化之后推送）。
            pushDlssConfig();
            // XeSS 超分配置（与 DLSS 超分互斥，原生侧优先 DLSS）。
            pushXessConfig();
            // Reflex AntiLag 低延迟帧对齐配置。
            pushReflexConfig();
            return new GpuDevice(device, criticalShaderLoader);
        } catch (Throwable t) {
            LOGGER.error("[dx12] D3D12 self-test failed", t);
            throw new BackendCreationException(
                "DX12 self-test failed: " + t, BackendCreationException.Reason.OTHER);
        }
    }

    /**
     * 把配置中的上采样参数推送到原生 blit 管线。
     * 设备创建后调用一次；视频设置里改动时也可直接调用。
     */
    public static void pushUpscaleParams() {
        Dx12Config cfg = Dx12Config.getInstance();
        Dx12Native.dx12SetUpscaleParams(cfg.getUpscaleMode(), cfg.getUpscaleSharpness() / 100.0f);
    }

    /**
     * 把配置中的帧生成参数推送到原生渲染线程。
     * 设备创建后调用一次；视频设置里改动时也可直接调用。
     */
    public static void pushFrameGenParams() {
        Dx12Config cfg = Dx12Config.getInstance();
        // DLSS-G 开启时关闭自研插帧：两套帧生成同时 Present 会互相抢 back buffer。
        int mode = cfg.isCustomFrameGenActive() ? 1 : 0;
        Dx12Native.dx12SetFrameGenParams(mode, cfg.getFrameGenStrength() / 100.0f,
            cfg.getFrameGenFrames());
    }

    /**
     * 把 DLSS 超分/帧生成配置推送到原生侧。
     *
     * @return DLSS 超分是否可用（无 NVIDIA 显卡/驱动不支持时为 false）
     */
    public static boolean pushDlssConfig() {
        Dx12Config cfg = Dx12Config.getInstance();
        boolean srAvailable;
        boolean fgAvailable = false;
        try {
            srAvailable = Dx12Native.dx12SetDlssConfig(
                cfg.getDlssSr() == 1, cfg.getDlssQuality(), cfg.getDlssPreset(),
                cfg.getDlssFg() == 1, cfg.getDlssFgFrames());
            fgAvailable = Dx12Native.dx12DlssIsFgAvailable();
        } catch (Throwable t) {
            LOGGER.warn("[dx12] DLSS config push failed: {}", t.toString());
            srAvailable = false;
        }
        DlssFrameCapture.setSrAvailable(srAvailable);
        DlssFrameCapture.setFgAvailable(fgAvailable);
        // DLSS-G 开关会改变自研插帧是否生效，同步一次。
        pushFrameGenParams();
        // 配置变化会让时间历史失效（质量档/预设/尺寸都可能变化）。
        try {
            Dx12Native.dx12DlssReset();
        } catch (Throwable ignored) {
        }
        LOGGER.info("[dx12] DLSS config: sr={} quality={} preset={} fg={} frames={} srAvailable={} fgAvailable={}",
            cfg.getDlssSr(), cfg.getDlssQuality(), cfg.getDlssPreset(),
            cfg.getDlssFg(), cfg.getDlssFgFrames(), srAvailable, fgAvailable);
        return srAvailable;
    }

    /**
     * 把 XeSS 超分配置推送到原生侧。
     *
     * @return XeSS 是否可用（libxess.dll 缺失或设备不支持 SM 6.4 时为 false）
     */
    public static boolean pushXessConfig() {
        Dx12Config cfg = Dx12Config.getInstance();
        boolean available;
        try {
            available = Dx12Native.dx12SetXessConfig(
                cfg.getXessSr() == 1, cfg.getXessQuality());
        } catch (Throwable t) {
            LOGGER.warn("[dx12] XeSS config push failed: {}", t.toString());
            available = false;
        }
        DlssFrameCapture.setXessAvailable(available);
        // 超分后端切换会改变 jitter 与历史状态，统一重置一次。
        try {
            Dx12Native.dx12DlssReset();
        } catch (Throwable ignored) {
        }
        LOGGER.info("[dx12] XeSS config: sr={} quality={} available={}",
            cfg.getXessSr(), cfg.getXessQuality(), available);
        return available;
    }

    /** 读取原生侧 XeSS 状态（一行文案），供视频设置界面显示。 */
    public static String getXessStatus() {
        return Dx12Native.dx12GetXessStatus();
    }

    /** Push Reflex AntiLag settings (mode / backend / offset / FPS cap) to native DX12. */
    public static void pushReflexConfig() {
        Dx12Config cfg = Dx12Config.getInstance();
        int fpsLimit = 0;
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.options != null) {
                fpsLimit = mc.options.framerateLimit().get();
            }
        } catch (Throwable ignored) {
        }
        try {
            Dx12Native.dx12ReflexSetConfig(
                cfg.getReflexMode(), cfg.getReflexBackend(), cfg.getReflexOffsetUs(), fpsLimit);
            reflexActive = cfg.getReflexMode() != 0;
        } catch (Throwable t) {
            reflexActive = false;
            LOGGER.warn("[dx12] Reflex config push failed: {}", t.toString());
        }
        LOGGER.info("[dx12] Reflex config: mode={} backend={} offsetUs={} fpsLimit={}",
            cfg.getReflexMode(), cfg.getReflexBackend(), cfg.getReflexOffsetUs(), fpsLimit);
    }

    /** Single-line Reflex status string for the Display settings page. */
    public static String getReflexStatus() {
        if (!Dx12Native.isLoaded()) {
            return "";
        }
        try {
            return Dx12Native.dx12ReflexGetStatus();
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 把配置中的 NGX（DLSS）App ID / Project ID 推送到原生侧。
     * 两者都为空时原生侧只写一条日志，DLSS 通道保持关闭。
     * 数据目录取 {@code <user.dir>/dx12mod}：与 dx12_mc.dll 同目录，NGX 从这里
     * 找 nvngx_dlss.dll，并写日志/临时文件。
     */
    public static void pushNgxConfig() {
        Dx12Config cfg = Dx12Config.getInstance();
        String appDataPath = java.nio.file.Path.of(System.getProperty("user.dir"), "dx12mod")
            .toAbsolutePath().toString();
        Dx12Native.dx12SetNgxConfig(cfg.getNgxAppId(), cfg.getNgxProjectId(), appDataPath);
        // 原生侧的 stderr（dbgLog）不会进启动器日志，这里把 NGX 状态转成 Java 日志，
        // 否则初始化成功与否、失败码是多少在 latest.log 里完全看不到。
        LOGGER.info("[dx12] {}", getNgxStatus());
    }

    /** 读取原生侧 NGX 状态（一行文案），供视频设置界面显示。 */
    public static String getNgxStatus() {
        return Dx12Native.dx12GetNgxStatus();
    }
}
