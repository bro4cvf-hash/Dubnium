// JNI 桥（P5：DXGI swapchain surface）。
// 与 Java 侧 com.xgdt.dx12.dx12.Dx12Native 的 native 声明一一对应。
// 独立文件避免与 jni_bridge.cpp 冲突（IDE 曾锁定该文件）。

#include "jni_bridge_p5_internal.h"

#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

#include "dx12_device.h"
#include "dx12_reflex.h"
#include "ngx_dlss.h"
#include "ngx_dlss_render.h"
#include "xess_render.h"

using namespace dx12mc;
using dx12mc_jni_p5::toCtx;
using dx12mc_jni_p5::toObject;
using dx12mc_jni_p5::toSurface;

extern "C" {

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12CreateSurface(
    JNIEnv* env, jclass, jlong hwnd) {
    std::fprintf(stderr, "[dx12] dx12CreateSurface: JNI hwnd=0x%llx (long=%lld)\n",
        (unsigned long long)hwnd, (long long)hwnd);
    std::string err;
    Dx12Surface* s = createSurface(static_cast<uintptr_t>(hwnd), err);
    if (!s) {
        std::fprintf(stderr, "[dx12] dx12CreateSurface: %s\n", err.c_str());
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(s));
}

JNIEXPORT jintArray JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SurfacePresentModes(
    JNIEnv* env, jclass) {
    std::vector<int> modes = surfacePresentModes();
    jintArray out = env->NewIntArray((jsize)modes.size());
    if (out) {
        env->SetIntArrayRegion(out, 0, (jsize)modes.size(), modes.data());
    }
    return out;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ConfigureSurface(
    JNIEnv* env, jclass, jlong surface, jint width, jint height, jint presentMode) {
    std::string err;
    if (!configureSurface(toSurface(surface), width, height, presentMode, err)) {
        // 此前仅 fprintf(stderr) -> 不进 dx12-native.log；configure 失败正是
        // MC surfaceIsInvalid -> 画面冻结的根因，必须镜像到 native log。
        dbgLog("dx12ConfigureSurface FAILED %dx%d mode=%d: %s",
            width, height, presentMode, err.c_str());
        return JNI_FALSE;
    }
    dbgLogInfo("dx12ConfigureSurface: ok %dx%d mode=%d", width, height, presentMode);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AcquireSurface(
    JNIEnv* env, jclass, jlong surface) {
    std::string err;
    if (!acquireSurface(toSurface(surface), err)) {
        std::fprintf(stderr, "[dx12] dx12AcquireSurface: %s\n", err.c_str());
        return JNI_FALSE;
    }
    // 逐帧诊断（每帧 1 次 stderr+文件 flush）→ DEBUG，需 DX12_LOG_VERBOSE=1 才输出。
    dbgLogDebug("acquireSurface: ok surface=%p", toSurface(surface));
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12BlitSurface(
    JNIEnv* env, jclass, jlong ctx, jlong surface, jlong texture) {
    std::string err;
    if (!blitSurface(toCtx(ctx), toSurface(surface), toObject(texture), err)) {
        std::fprintf(stderr, "[dx12] dx12BlitSurface: %s\n", err.c_str());
        return;
    }
    dbgLogInfo("blitSurface: ok ctx=%p surface=%p texture=%p",
        toCtx(ctx), toSurface(surface), toObject(texture));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetUpscaleParams(
    JNIEnv*, jclass, jint mode, jfloat sharpness) {
    setBlitUpscaleParams((int)mode, (float)sharpness);
    dbgLogInfo("dx12SetUpscaleParams: mode=%d sharpness=%.2f", (int)mode, (float)sharpness);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetFrameGenParams(
    JNIEnv*, jclass, jint mode, jfloat weight, jint frames) {
    setFrameGenParams((int)mode, (float)weight, (int)frames);
    dbgLogInfo("dx12SetFrameGenParams: mode=%d weight=%.2f frames=%d",
        (int)mode, (float)weight, (int)frames);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetSoftwareFgActive(
    JNIEnv*, jclass, jboolean active) {
    ngxDlssSetSoftwareFgActive(active == JNI_TRUE);
}

// NGX（DLSS）配置推送：设备创建后由 Java 侧调用一次。
// App ID / Project ID 都为空时，原生侧只记一条日志并保持 DLSS 通道关闭。
JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetNgxConfig(
    JNIEnv* env, jclass, jstring appId, jstring projectId, jstring appDataPath) {
    auto read = [&](jstring s) -> std::string {
        if (!s) {
            return std::string();
        }
        const char* c = env->GetStringUTFChars(s, nullptr);
        std::string out = c ? c : "";
        if (c) {
            env->ReleaseStringUTFChars(s, c);
        }
        return out;
    };
    ngxSetConfig(read(appId), read(projectId), read(appDataPath));
}

// 返回一行 NGX 状态供「图形增强」页显示（详细原因仍写 debug.log）。
JNIEXPORT jstring JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12GetNgxStatus(
    JNIEnv* env, jclass) {
    NgxState st = ngxGetState();
    std::string text;
    if (!st.configured) {
        text = "NGX: 未配置 App ID，DLSS 关闭";
    } else if (!st.initialized) {
        text = "NGX: 初始化失败（详见 debug.log）";
    } else {
        text = std::string("NGX: 已就绪 · DLSS 超分")
            + (st.dlssAvailable ? "可用" : "不可用") + " · 帧生成"
            + (st.frameGenAvailable ? "可用" : "不可用");
    }
    return env->NewStringUTF(text.c_str());
}

// DLSS 渲染配置：Java 侧每次修改选项后推送。返回 DLSS 超分是否可用。
JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetDlssConfig(
    JNIEnv*, jclass, jboolean sr, jint quality, jint preset, jboolean fg,
    jint frames) {
    NgxDlssConfig cfg;
    cfg.srEnabled = sr == JNI_TRUE;
    cfg.quality = (int)quality;
    cfg.preset = (int)preset;
    cfg.fgEnabled = fg == JNI_TRUE;
    cfg.fgFrames = (int)frames;
    ngxDlssSetConfig(cfg);
    return ngxDlssIsSrAvailable() ? JNI_TRUE : JNI_FALSE;
}

// 每帧开始：清空捕获状态并推进原生帧号。
JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DlssBeginFrame(
    JNIEnv*, jclass, jboolean active, jboolean notRenderingGameFrames) {
    ngxDlssBeginFrame(active == JNI_TRUE, notRenderingGameFrames == JNI_TRUE);
}

// 世界渲染完成、深度尚未清除时捕获深度并生成相机运动矢量。
JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DlssCaptureFrame(
    JNIEnv* env, jclass, jlong ctx, jlong surface, jlong depthTex,
    jfloatArray data) {
    if (!data) return JNI_FALSE;
    jsize len = env->GetArrayLength(data);
    if (len <= 0) return JNI_FALSE;
    jfloat* buf = env->GetFloatArrayElements(data, nullptr);
    if (!buf) return JNI_FALSE;
    std::string err;
    bool ok = ngxDlssCaptureFrame(toCtx(ctx), toSurface(surface),
        toObject(depthTex), buf, (int)len, err);
    env->ReleaseFloatArrayElements(data, buf, JNI_ABORT);
    if (!ok && !err.empty()) {
        static std::string lastErr;
        if (err != lastErr) {
            lastErr = err;
            dbgLog("dx12DlssCaptureFrame: %s", err.c_str());
        }
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DlssReset(
    JNIEnv*, jclass) {
    ngxDlssReset();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DlssIsSrActive(
    JNIEnv*, jclass) {
    return ngxDlssIsSrActive() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DlssIsFgActive(
    JNIEnv*, jclass) {
    return ngxDlssIsFgActive() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DlssIsSrAvailable(
    JNIEnv*, jclass) {
    return ngxDlssIsSrAvailable() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DlssIsFgAvailable(
    JNIEnv*, jclass) {
    return ngxDlssIsFgAvailable() ? JNI_TRUE : JNI_FALSE;
}

// XeSS 超分配置：Java 侧每次修改选项后推送。返回 XeSS 是否可用。
JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetXessConfig(
    JNIEnv*, jclass, jboolean enabled, jint quality) {
    XessConfig cfg;
    cfg.enabled = enabled == JNI_TRUE;
    cfg.quality = (int)quality;
    xessSetConfig(cfg);
    return xessIsAvailable() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12XessIsAvailable(
    JNIEnv*, jclass) {
    return xessIsAvailable() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12XessIsActive(
    JNIEnv*, jclass) {
    return xessIsActive() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12GetXessStatus(
    JNIEnv* env, jclass) {
    std::string text = xessStatusText();
    return env->NewStringUTF(text.c_str());
}

// Reflex AntiLag low-latency frame pacing JNI bridge.
JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ReflexSetConfig(
    JNIEnv*, jclass, jint mode, jint backend, jint offsetUs, jint fpsLimit) {
    ReflexConfig cfg;
    cfg.mode = (int)mode;
    cfg.backend = (int)backend;
    cfg.offsetUs = (int)offsetUs;
    cfg.fpsLimit = (int)fpsLimit;
    reflexSetConfig(cfg);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ReflexBeginFrame(
    JNIEnv*, jclass, jint fpsLimit) {
    reflexBeginFrame((int)fpsLimit);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ReflexMarker(
    JNIEnv*, jclass, jint markerType) {
    if (markerType >= 0 && markerType <= 6) {
        reflexMark(static_cast<ReflexMarkerType>(markerType));
    }
}

JNIEXPORT jstring JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ReflexGetStatus(
    JNIEnv* env, jclass) {
    std::string text = reflexStatusText();
    return env->NewStringUTF(text.c_str());
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ReflexIsActive(
    JNIEnv*, jclass) {
    return reflexIsActive() ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
