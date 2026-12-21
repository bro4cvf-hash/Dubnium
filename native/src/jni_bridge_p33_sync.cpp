// JNI 桥（P33：主列表执行 Bundle、资源屏障准备与 MainCommandExecutor）。

#include "jni_bridge_p33_internal.h"

using namespace dx12mc;
using dx12mc_jni_p33::bufferInitialState;
using dx12mc_jni_p33::logFail;
using dx12mc_jni_p33::toPtr;

extern "C" {

// ===========================================================================
// 在既有（同步）命令列表上执行 bundle
// ===========================================================================

JNIEXPORT jint JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncCurrentFrameSlot(
    JNIEnv*, jclass, jlong ctx) {
    CommandContext* c = toPtr<CommandContext>(ctx);
    if (!c) return -1;
    return (jint)currentDrawFrameSlot(c);
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncCurrentFrameValue(
    JNIEnv*, jclass, jlong ctx) {
    CommandContext* c = toPtr<CommandContext>(ctx);
    if (!c) return -1;
    return (jlong)c->fenceValue;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12ExecuteBundle(
    JNIEnv*, jclass, jlong ctx, jlong bundle) {
    CommandContext* c = toPtr<CommandContext>(ctx);
    auto* b = reinterpret_cast<ID3D12GraphicsCommandList*>(static_cast<uintptr_t>(bundle));
    if (!c || !c->commandList || !c->listOpen || !b) {
        logFail("dx12ExecuteBundle: invalid args");
        return JNI_FALSE;
    }
    c->commandList->ExecuteBundle(b);
    // P64+Wave2B：bundle 内设置的 PSO/根签名/VB/IB/描述符不会回滚到父列表，
    // 之后父列表的绑定状态不再可知 → 统一作废命令列表状态缓存。
    invalidateCommandStateCaches(c);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncPrepareCBVBuffers(
    JNIEnv* env, jclass, jlong ctx, jlongArray buffers) {
    CommandContext* c = toPtr<CommandContext>(ctx);
    if (!c || !c->listOpen || !buffers) return JNI_FALSE;
    const jsize n = env->GetArrayLength(buffers);
    if (n <= 0) return JNI_TRUE;
    constexpr jsize kStackBuf = 64;
    jlong stackBuf[kStackBuf];
    std::vector<jlong> vecBuf;
    jlong* raw = stackBuf;
    if (n > kStackBuf) { vecBuf.resize((size_t)n); raw = vecBuf.data(); }
    env->GetLongArrayRegion(buffers, 0, n, raw);
    if (env->ExceptionCheck()) return JNI_FALSE;
    constexpr UINT kMaxBarriers = 32;
    D3D12_RESOURCE_BARRIER barriers[kMaxBarriers];
    UINT barrierCount = 0;
    for (jsize i = 0; i < n; ++i) {
        Dx12Object* buf = toPtr<Dx12Object>(raw[(size_t)i]);
        if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) continue;
        if (buf->heapType == D3D12_HEAP_TYPE_UPLOAD ||
            buf->heapType == D3D12_HEAP_TYPE_READBACK) {
            continue;
        }
        appendTransition(c, buf->resource.Get(), bufferInitialState(buf->heapType),
            D3D12_RESOURCE_STATE_VERTEX_AND_CONSTANT_BUFFER,
            barriers, barrierCount, kMaxBarriers);
    }
    if (barrierCount > 0) c->commandList->ResourceBarrier(barrierCount, barriers);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncPrepareTextureViews(
    JNIEnv* env, jclass, jlong ctx, jlongArray views) {
    CommandContext* c = toPtr<CommandContext>(ctx);
    if (!c || !c->listOpen || !views) return JNI_FALSE;
    const jsize n = env->GetArrayLength(views);
    if (n <= 0) return JNI_TRUE;
    constexpr jsize kStackBuf = 64;
    jlong stackBuf[kStackBuf];
    std::vector<jlong> vecBuf;
    jlong* raw = stackBuf;
    if (n > kStackBuf) { vecBuf.resize((size_t)n); raw = vecBuf.data(); }
    env->GetLongArrayRegion(views, 0, n, raw);
    if (env->ExceptionCheck()) return JNI_FALSE;
    constexpr UINT kMaxBarriers = 32;
    D3D12_RESOURCE_BARRIER barriers[kMaxBarriers];
    UINT barrierCount = 0;
    const D3D12_RESOURCE_STATES targetState =
        D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE
        | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
    for (jsize i = 0; i < n; ++i) {
        Dx12Object* v = toPtr<Dx12Object>(raw[(size_t)i]);
        if (!v || !v->sourceTexture || !v->sourceTexture->resource) continue;
        appendTransition(c, v->sourceTexture->resource.Get(), D3D12_RESOURCE_STATE_COMMON,
            targetState, barriers, barrierCount, kMaxBarriers);
    }
    if (barrierCount > 0) c->commandList->ResourceBarrier(barrierCount, barriers);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncPrepareIndexBuffers(
    JNIEnv* env, jclass, jlong ctx, jlongArray buffers) {
    CommandContext* c = toPtr<CommandContext>(ctx);
    if (!c || !c->listOpen || !buffers) return JNI_FALSE;
    const jsize n = env->GetArrayLength(buffers);
    if (n <= 0) return JNI_TRUE;
    constexpr jsize kStackBuf = 64;
    jlong stackBuf[kStackBuf];
    std::vector<jlong> vecBuf;
    jlong* raw = stackBuf;
    if (n > kStackBuf) { vecBuf.resize((size_t)n); raw = vecBuf.data(); }
    env->GetLongArrayRegion(buffers, 0, n, raw);
    if (env->ExceptionCheck()) return JNI_FALSE;
    constexpr UINT kMaxBarriers = 32;
    D3D12_RESOURCE_BARRIER barriers[kMaxBarriers];
    UINT barrierCount = 0;
    for (jsize i = 0; i < n; ++i) {
        Dx12Object* buf = toPtr<Dx12Object>(raw[(size_t)i]);
        if (!buf || buf->kind != Dx12Object::Kind::Buffer || !buf->resource) continue;
        if (buf->heapType == D3D12_HEAP_TYPE_UPLOAD ||
            buf->heapType == D3D12_HEAP_TYPE_READBACK) {
            continue;
        }
        appendTransition(c, buf->resource.Get(), bufferInitialState(buf->heapType),
            D3D12_RESOURCE_STATE_INDEX_BUFFER,
            barriers, barrierCount, kMaxBarriers);
    }
    if (barrierCount > 0) c->commandList->ResourceBarrier(barrierCount, barriers);
    return JNI_TRUE;
}

// ===========================================================================
// 主 Command List 执行器
// ===========================================================================

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncExecutorCreate(JNIEnv*, jclass) {
    DeviceContext& dc = deviceContextForJni();
    if (!dc.device || !dc.queue) {
        logFail("dx12AsyncExecutorCreate: device/queue not ready");
        return 0;
    }
    auto* exec = new MainCommandExecutor();
    if (!exec->init(dc.device.Get(), dc.queue.Get())) {
        logFail("dx12AsyncExecutorCreate: init");
        delete exec;
        return 0;
    }
    return (jlong)(uintptr_t)exec;
}

JNIEXPORT void JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncExecutorDestroy(JNIEnv*, jclass, jlong exec) {
    delete toPtr<MainCommandExecutor>(exec);
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncExecutorTryBeginFrame(
    JNIEnv*, jclass, jlong exec) {
    MainCommandExecutor* e = toPtr<MainCommandExecutor>(exec);
    return (e && e->tryBeginFrame()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncExecutorAddBundle(
    JNIEnv*, jclass, jlong exec, jlong bundle) {
    MainCommandExecutor* e = toPtr<MainCommandExecutor>(exec);
    if (!e) return JNI_FALSE;
    auto* list = reinterpret_cast<ID3D12GraphicsCommandList*>(static_cast<uintptr_t>(bundle));
    return e->addBundle(list) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncExecutorAddTransition(
    JNIEnv*, jclass, jlong exec, jlong object, jint stateBefore, jint stateAfter) {
    MainCommandExecutor* e = toPtr<MainCommandExecutor>(exec);
    Dx12Object* obj = toPtr<Dx12Object>(object);
    if (!e || !obj || !obj->resource) {
        logFail("dx12AsyncExecutorAddTransition: invalid args");
        return JNI_FALSE;
    }
    return e->addTransition(obj->resource.Get(),
        (D3D12_RESOURCE_STATES)stateBefore,
        (D3D12_RESOURCE_STATES)stateAfter) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncExecutorEndFrame(JNIEnv*, jclass, jlong exec) {
    MainCommandExecutor* e = toPtr<MainCommandExecutor>(exec);
    return e ? (jlong)e->endFrame() : 0;
}

JNIEXPORT jlong JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncExecutorLastFenceValue(
    JNIEnv*, jclass, jlong exec) {
    MainCommandExecutor* e = toPtr<MainCommandExecutor>(exec);
    return e ? (jlong)e->lastFenceValue() : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncExecutorIsFrameInProgress(
    JNIEnv*, jclass, jlong exec) {
    MainCommandExecutor* e = toPtr<MainCommandExecutor>(exec);
    return (e && e->isFrameInProgress()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_xgdt_dx12_dx12_Dx12Native_dx12AsyncExecutorWaitFrame(
    JNIEnv*, jclass, jlong exec, jlong fenceValue, jlong timeoutMs) {
    MainCommandExecutor* e = toPtr<MainCommandExecutor>(exec);
    if (!e) return JNI_FALSE;
    return e->waitForFrame((UINT64)fenceValue,
        (UINT64)(timeoutMs < 0 ? 0 : timeoutMs)) ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
