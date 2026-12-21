package com.xgdt.dx12.dx12;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Extracts and loads {@code dx12_mc.dll} from the mod JAR into {@code <user.dir>/dx12mod/}.
 * Separated from {@link Dx12Native} so {@link Dx12Native} holds only JNI declarations.
 */
final class NativeLibLoader {
    private static boolean loaded = false;

    /**
     * 高频诊断日志开关：设置环境变量 DX12_LOG_VERBOSE=1 开启，默认关闭。
     * 与 native 侧日志级别同款环境变量；Java 端每帧/每调用的诊断打印均以此门控，
     * 避免海量 System.err 同步 I/O 拖垮帧率（P29 帧数修复）。
     */
    static final boolean LOG_VERBOSE = "1".equals(System.getenv("DX12_LOG_VERBOSE"));

    /**
     * 帧时间插桩开关（P3）：设置环境变量 DX12_PROF=1 开启，默认关闭。
     * 与 LOG_VERBOSE 分离——后者会附带大量诊断日志，会干扰计时。
     */
    static final boolean PROF = LOG_VERBOSE || "1".equals(System.getenv("DX12_PROF"));

    private NativeLibLoader() {
    }

    /** native 库是否加载成功（OpenGL 回退时为 false，调用 native 方法会抛 UnsatisfiedLinkError）。 */
    static boolean isLoaded() {
        return loaded;
    }

    static void loadNativeLibrary() {
        if (loaded) return;
        try {
            String libName = "dx12_mc.dll";
            Path dllDir = Path.of(System.getProperty("user.dir"), "dx12mod");
            Files.createDirectories(dllDir);
            Path dllPath = dllDir.resolve(libName);

            // 与 JAR 内资源做**内容比对**：只有本地文件与 JAR 内字节完全相同时才
            // 跳过提取，否则一律用 JAR 里的 DLL 覆盖本地。
            // 早期用「本地 mtime 更新 且 大小相同」判定，但 JAR 条目时间戳固定为
            // 1980 epoch、且不同内容的 DLL 可能大小恰好相同 —— 会导致新 DLL 被旧
            // 本地文件挡住（曾导致 native 改动一直不生效）。
            boolean useJarDll = true;
            if (Files.exists(dllPath)) {
                try (InputStream in = Dx12Native.class.getResourceAsStream("/" + libName)) {
                    if (in != null) {
                        byte[] jarBytes = in.readAllBytes();
                        byte[] localBytes = Files.readAllBytes(dllPath);
                        if (java.util.Arrays.equals(jarBytes, localBytes)) {
                            useJarDll = false;
                        }
                    }
                } catch (Exception ignored) {}
            }

            if (useJarDll) {
                try (InputStream in = Dx12Native.class.getResourceAsStream("/" + libName)) {
                    if (in != null) {
                        Files.copy(in, dllPath, StandardCopyOption.REPLACE_EXISTING);
                    } else {
                        System.err.println("[dx12] " + libName + " not found in JAR resources");
                        return;
                    }
                }
            }

            System.load(dllPath.toAbsolutePath().toString());
            loaded = true;
            System.out.println("[dx12] Native library loaded from: " + dllPath);
            System.out.println("[dx12] 高频调试日志"
                + (LOG_VERBOSE ? "已开启 (DX12_LOG_VERBOSE=1)" : "已关闭，如需开启请设置环境变量 DX12_LOG_VERBOSE=1"));
            System.out.println("[dx12] 诊断 GREEN 着色器注入"
                + (Dx12ShaderCompiler.isDiagGreen() ? "已开启 (DX12_DIAG_GREEN=1)" : "已关闭，如需开启请设置环境变量 DX12_DIAG_GREEN=1"));
            System.out.println("[dx12] 诊断 WHITE 着色器注入"
                + (Dx12ShaderCompiler.isDiagWhite() ? "已开启 (DX12_DIAG_WHITE=1)" : "已关闭，如需开启请设置环境变量 DX12_DIAG_WHITE=1"));
        } catch (Exception e) {
            System.err.println("[dx12] Failed to load native library: " + e.getMessage());
        }
    }
}
