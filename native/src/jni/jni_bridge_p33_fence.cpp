// JNI 桥（P33：Fence 管理器与 JVM 回调）。

#include "jni_bridge_p33_internal.h"

using namespace dx12mc;
using dx12mc_jni_p33::JavaCallbackCtx;
using dx12mc_jni_p33::logFail;
using dx12mc_jni_p33::toPtr;

namespace dx12mc_jni_p33 {

static JavaVM* g_jvm = nullptr;
static std::atomic<jmethodID> g_onFenceCompleteMid{nullptr};

bool ensureJvm(JNIEnv* env) {
    if (g_jvm) return true;
    if (!env) return false;
    return env->GetJavaVM(&g_jvm) == JNI_OK;
}

jmethodID ensureFenceCallbackMid(JNIEnv* env, jobject callback) {
    jmethodID mid = g_onFenceCompleteMid.load(std::memory_order_acquire);
    if (mid) return mid;
    if (!env) return nullptr;
    // 在调用线程（持有模组 ClassLoader）上解析接口方法，所有实现类共享虚派发。
    jclass iface = env->FindClass("com/xgdt/dx12/dx12/Dx12FenceCallback");
    if (iface) {
        mid = env->GetMethodID(iface, "onFenceComplete", "(JZ)V");
        env->DeleteLocalRef(iface);
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (mid) {
            g_onFenceCompleteMid.store(mid, std::memory_order_release);
            return mid;
        }
    } else if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        if (cls) {
            mid = env->GetMethodID(cls, "onFenceComplete", "(JZ)V");
            env->DeleteLocalRef(cls);
            if (env->ExceptionCheck()) env->ExceptionClear();
            return mid;
        }
    }
    return nullptr;
}

void invokeJavaFenceCallback(JavaCallbackCtx* ctx, jlong fenceValue, bool success) {
    if (!ctx) return;
    if (ctx->fired.exchange(true)) return;
    if (!g_jvm || !ctx->globalRef) {
        delete ctx;
        return;
    }

    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_8) == JNI_EDETACHED) {
        if (g_jvm->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr) != JNI_OK) {
            delete ctx;
            return;
        }
        attached = true;
    }

    if (env) {
        jmethodID mid = ctx->mid;
        if (!mid) {
            mid = g_onFenceCompleteMid.load(std::memory_order_acquire);
        }
        if (!mid) {
            jclass cls = env->GetObjectClass(ctx->globalRef);
            mid = cls ? env->GetMethodID(cls, "onFenceComplete", "(JZ)V") : nullptr;
            if (cls) env->DeleteLocalRef(cls);
        }
        if (mid) {
            env->CallVoidMethod(ctx->globalRef, mid, fenceValue,
                success ? JNI_TRUE : JNI_FALSE);
        }
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteGlobalRef(ctx->globalRef);
    }
    if (attached) g_jvm->DetachCurrentThread();
    delete ctx;
}

}  // namespace dx12mc_jni_p33

extern "C" {

// ===========================================================================
// Fence 管理器
// ===========================================================================

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncFenceCreate(JNIEnv*, jclass) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device || !dc.queue) {
        logFail("dx12AsyncFenceCreate: device/queue not ready");
        return 0;
    }
    auto* mgr = new AsyncFenceManager();
    if (!mgr->init(dc.device.Get(), dc.queue.Get())) {
        logFail("dx12AsyncFenceCreate: init");
        delete mgr;
        return 0;
    }
    return (jlong)(uintptr_t)mgr;
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncFenceDestroy(JNIEnv*, jclass, jlong mgr) {
    delete toPtr<AsyncFenceManager>(mgr);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncFenceSignal(
    JNIEnv*, jclass, jlong mgr, jlong value) {
    AsyncFenceManager* m = toPtr<AsyncFenceManager>(mgr);
    if (!m || !m->signal((UINT64)value)) return JNI_FALSE;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncFenceWait(
    JNIEnv*, jclass, jlong mgr, jlong value, jlong timeoutMs) {
    AsyncFenceManager* m = toPtr<AsyncFenceManager>(mgr);
    if (!m) return JNI_FALSE;
    return m->waitFence((UINT64)value, (UINT64)(timeoutMs < 0 ? 0 : timeoutMs))
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncFenceIsComplete(
    JNIEnv*, jclass, jlong mgr, jlong value) {
    AsyncFenceManager* m = toPtr<AsyncFenceManager>(mgr);
    if (!m) return JNI_FALSE;
    return m->isFenceComplete((UINT64)value) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncFenceRegisterCallback(
    JNIEnv* env, jclass, jlong mgr, jlong value, jobject callback, jlong timeoutMs) {
    AsyncFenceManager* m = toPtr<AsyncFenceManager>(mgr);
    if (!m || !callback) {
        logFail("dx12AsyncFenceRegisterCallback: invalid args");
        return JNI_FALSE;
    }
    if (!dx12mc_jni_p33::ensureJvm(env)) {
        logFail("dx12AsyncFenceRegisterCallback: GetJavaVM");
        return JNI_FALSE;
    }
    auto* ctx = new JavaCallbackCtx();
    ctx->globalRef = env->NewGlobalRef(callback);
    ctx->mid = dx12mc_jni_p33::ensureFenceCallbackMid(env, callback);
    if (!ctx->globalRef) {
        delete ctx;
        return JNI_FALSE;
    }
    m->registerCallback((UINT64)value,
        [ctx](UINT64 v, bool ok) { dx12mc_jni_p33::invokeJavaFenceCallback(ctx, (jlong)v, ok); },
        (UINT64)(timeoutMs < 0 ? 0 : timeoutMs));
    return JNI_TRUE;
}

}  // extern "C"
