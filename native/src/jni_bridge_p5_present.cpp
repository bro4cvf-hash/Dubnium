// JNI 桥（P5：surface present、生命周期与帧生成统计）。

#include "jni_bridge_p5_internal.h"

#include <cstdint>

#include "dx12_device.h"

using namespace dx12mc;
using dx12mc_jni_p5::toObject;
using dx12mc_jni_p5::toSurface;

extern "C" {

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12PresentSurface(
    JNIEnv*, jclass, jlong surface) {
    // P33 fix（重复 Present 修复）：ASYNC 路径下，渲染线程在 submitCommandList 之后
    // 已经调用 presentSurface() 完成本帧的 Present，并置 gAsyncOwnsPresent=true。
    // Java 侧 GpuSurface.present() 在 encoder.submit() 之后调用本函数，若再 Present
    // 一次，swapchain 会连续 flip 两次，其中一帧的 back buffer 从未被渲染写入
    // → 表现为窗口闪烁各种颜色。这里消费该标记并跳过重复 Present。
    // P61（多帧飞行-延迟结算）：Java 侧 submit() 不再阻塞等渲染线程完成，于是
    // GpuSurface.present()（紧跟 submit()）可能在渲染线程 SetEvent(submitDone) 之前
    // 就执行——此刻 gAsyncOwnsPresent 尚未置位，若只看该标记就会**重复 Present**：
    // 主线程的 Present 与渲染线程的 ExecuteCommandLists/Present 并发操作同一 swapchain
    // → DEVICE_REMOVED 0x887A0005（native.log: "presentSurface: FAILED HRESULT 0x887A0005"）。
    // gAsyncRenderCtx 由 asyncRenderBeginFrame 置为本帧 ctx，直到**下一帧**结算
    // （settlePendingSubmit → dx12AsyncRenderWaitComplete）才清空；因此只要它非空，
    // 就说明本帧已交给渲染线程、Present 必由其完成，主线程必须跳过。
    if (gAsyncOwnsPresent || gAsyncRenderCtx != nullptr) {
        gAsyncOwnsPresent = false;
        // 逐帧诊断（每帧 1 次 stderr+文件 flush）→ DEBUG，需 DX12_LOG_VERBOSE=1 才输出。
        dbgLogDebug("dx12PresentSurface: skipped (async render thread owns present) surface=%p",
            toSurface(surface));
        return;
    }
    presentSurface(toSurface(surface));
    // 注意：present 的真实结果（ok / OCCLUDED / MODE_CHANGED / FAILED）由
    // presentSurface() 内部 dbgLog 打印；此处不再无条件打 "ok"（会掩盖
    // OCCLUDED/MODE_CHANGED 导致 MC 误判 suboptimal 的根因）。
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12WaitForPendingPresents(
    JNIEnv*, jclass) {
    waitForPendingPresents();
}

// 填充 [totalPresented, generatedPresented]：实际上屏帧计数，含帧生成插值帧。
JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12GetFrameGenStats(
    JNIEnv* env, jclass, jlongArray out) {
    if (!out || env->GetArrayLength(out) < 2) return;
    uint64_t total = 0, generated = 0;
    getPresentedFrameStats(total, generated);
    jlong values[2] = { (jlong)total, (jlong)generated };
    env->SetLongArrayRegion(out, 0, 2, values);
}

// 返回当前 acquire 的 back buffer 原始资源指针，供 Java 侧直接 blit/readback。
JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12GetBackBufferHandle(
    JNIEnv*, jclass, jlong surface) {
    return (jlong)getBackBufferHandle(toSurface(surface));
}

// P27 诊断：把指定纹理完整 dump 为 BMP + ASCII 缩略图。
// 复用 dbgReadbackTexturePixels（内部 waitIdle + 独立命令列表拷贝 +
// dbgDumpPixelsToFile 写 dx12_dump_<tag>.bmp，并在日志打印 ASCII 缩略图）。
// 注意：调用时纹理应处于 COMMON 状态（render pass 结束后），否则 barrier 验证失败。
JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DumpTextureToFile(
    JNIEnv* env, jclass, jlong texHandle, jstring tag) {
    const char* ctag = tag ? env->GetStringUTFChars(tag, nullptr) : nullptr;
    dbgReadbackTexturePixels(toObject(texHandle), ctag ? ctag : "tex");
    if (ctag) env->ReleaseStringUTFChars(tag, ctag);
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12IsSurfaceSuboptimal(
    JNIEnv* env, jclass, jlong surface) {
    Dx12Surface* s = toSurface(surface);
    return s ? (s->suboptimal ? JNI_TRUE : JNI_FALSE) : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DestroySurface(
    JNIEnv*, jclass, jlong surface) {
    destroySurface(toSurface(surface));
}

// P6 诊断：返回当前 active surface 的 native handle（用于 readback 游戏实际画面）。
// getActiveSurface() 在 acquireSurface 时被设置为最近创建/acquire 的 surface。
JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12GetActiveSurfaceHandle(
    JNIEnv*, jclass) {
    Dx12Surface* s = getActiveSurface();
    return s ? static_cast<jlong>(reinterpret_cast<uintptr_t>(s)) : 0L;
}

}  // extern "C"
