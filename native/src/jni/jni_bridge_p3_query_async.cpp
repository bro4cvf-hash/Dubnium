// JNI 桥接层（P3 查询池与 P33 异步渲染线程接口）。

#include "jni_bridge_p3_internal.h"

#include <cstdint>
#include <string>
#include <vector>

using dx12mc_jni_p3::throwJava;

extern "C" {

// ---------------------------------------------------------------------------
// P3：timestamp query pool
// ---------------------------------------------------------------------------

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12CreateQueryPool(
    JNIEnv* env, jclass, jint size) {
    std::string err;
    dx12mc::QueryPool* pool = dx12mc::createQueryPool(size, err);
    if (!pool) { throwJava(env, "dx12CreateQueryPool: " + err); return 0; }
    return reinterpret_cast<jlong>(pool);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DestroyQueryPool(
    JNIEnv*, jclass, jlong pool) {
    dx12mc::destroyQueryPool(reinterpret_cast<dx12mc::QueryPool*>(pool));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12WriteTimestamp(
    JNIEnv* env, jclass, jlong ctx, jlong pool, jint index) {
    std::string err;
    if (!dx12mc::writeTimestampToPool(
            reinterpret_cast<dx12mc::CommandContext*>(ctx),
            reinterpret_cast<dx12mc::QueryPool*>(pool), index, err)) {
        throwJava(env, "dx12WriteTimestamp: " + err);
    }
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ReadQueryValue(
    JNIEnv* env, jclass, jlong pool, jint index) {
    std::string err;
    long long out = 0;
    if (!dx12mc::readQueryValue(
            reinterpret_cast<dx12mc::QueryPool*>(pool), index, out, err)) {
        throwJava(env, "dx12ReadQueryValue: " + err); return 0;
    }
    return (jlong)out;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ReadQueryValues(
    JNIEnv* env, jclass, jlong pool, jint start, jint count, jlongArray out) {
    std::string err;
    constexpr jint kStackQueries = 64;
    long long stackBuf[kStackQueries];
    std::vector<long long> vecBuf;
    long long* buf = stackBuf;
    if (count > kStackQueries) {
        vecBuf.resize((size_t)count);
        buf = vecBuf.data();
    }
    if (!dx12mc::readQueryValues(
            reinterpret_cast<dx12mc::QueryPool*>(pool), start, count,
            buf, err)) {
        throwJava(env, "dx12ReadQueryValues: " + err); return;
    }
    env->SetLongArrayRegion(out, 0, count, (const jlong*)buf);
}

// ===========================================================================
// P33 async：独立渲染线程接口
// ===========================================================================

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12InitAsyncRenderer(
    JNIEnv* env, jclass, jint workerCount) {
    std::string err;
    if (!dx12mc::initAsyncRenderer((UINT)workerCount)) {
        throwJava(env, "dx12InitAsyncRenderer: " + err);
    }
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DestroyAsyncRenderer(
    JNIEnv* env, jclass) {
    dx12mc::destroyAsyncRenderer();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderBeginFrame(
    JNIEnv* env, jclass, jlong ctx) {
    std::string err;
    bool ok = dx12mc::asyncRenderBeginFrame(
        reinterpret_cast<dx12mc::CommandContext*>(ctx), err);
    if (!ok && !err.empty()) {
        throwJava(env, "dx12AsyncRenderBeginFrame: " + err);
    }
    return ok;
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderBeginFrameAndFence(
    JNIEnv* env, jclass, jlong ctx) {
    auto* c = reinterpret_cast<dx12mc::CommandContext*>(ctx);
    std::string err;
    if (!dx12mc::asyncRenderBeginFrame(c, err)) {
        if (!err.empty()) {
            throwJava(env, "dx12AsyncRenderBeginFrameAndFence: " + err);
        }
        return static_cast<jlong>(-1);
    }
    if (!dx12mc::asyncRenderWaitRecordingReady(c, 5000ULL)) {
        dx12mc::clearAsyncRenderCtx();
        return static_cast<jlong>(-2);
    }
    return static_cast<jlong>(dx12mc::currentQueueFenceValue());
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderWaitComplete(
    JNIEnv* env, jclass, jlong ctx, jlong timeoutMs) {
    std::string err;
    bool ok = dx12mc::asyncRenderWaitComplete(
        reinterpret_cast<dx12mc::CommandContext*>(ctx),
        (UINT64)timeoutMs, err);
    if (!ok && !err.empty()) {
        throwJava(env, "dx12AsyncRenderWaitComplete: " + err);
    }
    return ok;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderIsRecordingReady(
    JNIEnv* env, jclass, jlong ctx) {
    return dx12mc::asyncRenderIsRecordingReady(
        reinterpret_cast<dx12mc::CommandContext*>(ctx));
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncRenderWaitRecordingReady(
    JNIEnv* env, jclass, jlong ctx, jlong timeoutMs) {
    return dx12mc::asyncRenderWaitRecordingReady(
        reinterpret_cast<dx12mc::CommandContext*>(ctx), (UINT64)timeoutMs)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncSendCommandsReady(
    JNIEnv* env, jclass, jlong ctx) {
    dx12mc::asyncSendCommandsReady(
        reinterpret_cast<dx12mc::CommandContext*>(ctx));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12ClearAsyncRenderCtx(
    JNIEnv* env, jclass) {
    dx12mc::clearAsyncRenderCtx();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12IsListOpen(
    JNIEnv*, jclass, jlong ctx) {
    return dx12mc::isListOpen(reinterpret_cast<dx12mc::CommandContext*>(ctx)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12QueryThreadCycleTime(JNIEnv*, jclass) {
    ULONG64 cycles = 0;
    QueryThreadCycleTime(GetCurrentThread(), &cycles);
    return static_cast<jlong>(cycles);
}

}  // extern "C"
