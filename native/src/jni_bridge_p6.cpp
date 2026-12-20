// JNI 桥（P6：render pass 内的 draw 命令录制）。
// 与 Java 侧 com.xgdt.dx12.dx12.Dx12Native 的 native 声明一一对应。
// 独立文件避免与 jni_bridge.cpp 冲突（IDE 曾锁定该文件）。

#include <jni.h>

#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

#include "dx12_device.h"

using namespace dx12mc;

namespace {

CommandContext* toCtx(jlong handle) {
    return reinterpret_cast<CommandContext*>(static_cast<uintptr_t>(handle));
}

Dx12Object* toObject(jlong handle) {
    return reinterpret_cast<Dx12Object*>(static_cast<uintptr_t>(handle));
}

Dx12Pipeline* toPipeline(jlong handle) {
    return reinterpret_cast<Dx12Pipeline*>(static_cast<uintptr_t>(handle));
}

thread_local std::string tlErr;
thread_local std::vector<DrawBinding> tlBindings;
thread_local std::vector<jint> tlIdxCounts;
thread_local std::vector<jint> tlFirstIndices;
thread_local std::vector<jint> tlBaseVertices;
thread_local std::vector<jlong> tlCbvHandles;
thread_local std::vector<jlong> tlCbvOffsets;
thread_local std::vector<Dx12Object*> tlCbvObjs;

void logFail(const char* what, const std::string& err) {
    std::fprintf(stderr, "[dx12] %s: %s\n", what, err.c_str());
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetPipeline(
    JNIEnv*, jclass, jlong ctx, jlong pipeline, jboolean hasDepth) {
    std::string& err = tlErr;
    err.clear();
    if (!setPipeline(toCtx(ctx), toPipeline(pipeline), hasDepth == JNI_TRUE, err)) {
        logFail("dx12SetPipeline", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetScissor(
    JNIEnv*, jclass, jlong ctx, jint x, jint y, jint w, jint h) {
    std::string& err = tlErr;
    err.clear();
    if (!setScissor(toCtx(ctx), x, y, w, h, err)) {
        logFail("dx12SetScissor", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetVertexBuffer(
    JNIEnv*, jclass, jlong ctx, jint slot, jlong buffer, jlong offset, jint stride) {
    std::string& err = tlErr;
    err.clear();
    if (!setVertexBuffer(toCtx(ctx), slot, toObject(buffer), offset, stride, err)) {
        logFail("dx12SetVertexBuffer", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetIndexBuffer(
    JNIEnv*, jclass, jlong ctx, jlong buffer, jint indexType) {
    std::string& err = tlErr;
    err.clear();
    if (!setIndexBuffer(toCtx(ctx), toObject(buffer), indexType, err)) {
        logFail("dx12SetIndexBuffer", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static jboolean pushDescriptorsFromPtrs(
    JNIEnv* env, jlong ctx, jsize count,
    jintArray types, jlongArray buffers, jlongArray offsets,
    jlongArray lengths, jintArray texelFormats, jlongArray views,
    jint* typesPtr, jlong* bufPtr, jlong* offPtr,
    jlong* lenPtr, jint* texPtr, jlong* viewPtr) {
    env->GetIntArrayRegion(types, 0, count, typesPtr);
    env->GetLongArrayRegion(buffers, 0, count, bufPtr);
    env->GetLongArrayRegion(offsets, 0, count, offPtr);
    env->GetLongArrayRegion(lengths, 0, count, lenPtr);
    env->GetIntArrayRegion(texelFormats, 0, count, texPtr);
    env->GetLongArrayRegion(views, 0, count, viewPtr);

    std::vector<DrawBinding>& bindings = tlBindings;
    bindings.resize((size_t)count);
    DrawBinding* dst = bindings.data();
    for (jsize i = 0; i < count; ++i) {
        dst[i].type = (uint8_t)typesPtr[i];
        dst[i].buffer = toObject(bufPtr[i]);
        dst[i].offset = offPtr[i];
        dst[i].length = lenPtr[i];
        dst[i].texelFormat = texPtr[i];
        dst[i].view = toObject(viewPtr[i]);
    }
    std::string& err = tlErr;
    err.clear();
    if (!pushDescriptors(toCtx(ctx), bindings, err)) {
        logFail("dx12PushDescriptors", err);
        // Issue #10：Java 侧此前只看到 "dx12PushDescriptors failed"，native 侧的
        // 具体原因（描述符堆耗尽 / view 失效 / CBV 非法 等）仅 fprintf(stderr)，
        // 不会进入游戏日志 → 无法定位失败分支。这里把原因作为
        // IllegalStateException 抛回 Java（JNI 异常在从 native 返回 Java 时生效，
        // Java 调用点后续的通用 throw 不再执行）。
        if (env) {
            jclass cls = env->FindClass("java/lang/IllegalStateException");
            if (cls) {
                std::string msg = "dx12PushDescriptors failed: " + err;
                env->ThrowNew(cls, msg.c_str());
                env->DeleteLocalRef(cls);
            }
        }
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12PushDescriptors(
    JNIEnv* env, jclass, jlong ctx, jintArray types, jlongArray buffers,
    jlongArray offsets, jlongArray lengths, jintArray texelFormats, jlongArray views) {
    jsize count = env->GetArrayLength(types);
    if (count == 0) {
        return JNI_TRUE;
    }
    constexpr jsize kStackBindings = 32;
    if (count <= kStackBindings) {
        jint typesStack[kStackBindings];
        jlong bufStack[kStackBindings];
        jlong offStack[kStackBindings];
        jlong lenStack[kStackBindings];
        jint texStack[kStackBindings];
        jlong viewStack[kStackBindings];
        return pushDescriptorsFromPtrs(env, ctx, count,
            types, buffers, offsets, lengths, texelFormats, views,
            typesStack, bufStack, offStack, lenStack, texStack, viewStack);
    }
    std::vector<jint> typesVec((size_t)count), texVec((size_t)count);
    std::vector<jlong> bufVec((size_t)count), offVec((size_t)count),
        lenVec((size_t)count), viewVec((size_t)count);
    return pushDescriptorsFromPtrs(env, ctx, count,
        types, buffers, offsets, lengths, texelFormats, views,
        typesVec.data(), bufVec.data(), offVec.data(),
        lenVec.data(), texVec.data(), viewVec.data());
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DrawIndexed(
    JNIEnv*, jclass, jlong ctx, jint indexCount, jint instanceCount,
    jint firstIndex, jint baseVertex, jint firstInstance) {
    std::string& err = tlErr;
    err.clear();
    if (!drawIndexedInstanced(toCtx(ctx), (UINT)indexCount, (UINT)instanceCount,
            (INT)firstIndex, (INT)baseVertex, (UINT)firstInstance, err)) {
        logFail("dx12DrawIndexed", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Combined native fast-path: binds VB slot 0 + IB (with offset) + DrawIndexedInstanced in 1 JNI call.
JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12SetDrawBuffersAndDrawIndexed(
    JNIEnv*, jclass, jlong ctx,
    jlong vb, jlong vbOffset, jint vbStride,
    jlong ib, jlong ibOffset, jint indexType,
    jint indexCount, jint firstIndex, jint baseVertex,
    jint instanceCount, jint firstInstance) {
    std::string& err = tlErr;
    err.clear();
    if (!setDrawBuffersAndDrawIndexed(toCtx(ctx),
            toObject(vb), vbOffset, vbStride,
            toObject(ib), ibOffset, indexType,
            (UINT)indexCount, (INT)firstIndex, (INT)baseVertex,
            (UINT)instanceCount, (UINT)firstInstance, err)) {
        logFail("dx12SetDrawBuffersAndDrawIndexed", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12Draw(
    JNIEnv*, jclass, jlong ctx, jint vertexCount, jint instanceCount,
    jint firstVertex, jint firstInstance) {
    std::string& err = tlErr;
    err.clear();
    if (!drawInstanced(toCtx(ctx), (UINT)vertexCount, (UINT)instanceCount,
            (UINT)firstVertex, (UINT)firstInstance, err)) {
        logFail("dx12Draw", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DrawIndexedIndirect(
    JNIEnv*, jclass, jlong ctx, jlong commands, jlong offset, jint drawCount) {
    std::string& err = tlErr;
    err.clear();
    if (!drawIndexedIndirect(toCtx(ctx), toObject(commands), offset, (UINT)drawCount, err)) {
        logFail("dx12DrawIndexedIndirect", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DrawIndexedIndirectCount(
    JNIEnv*, jclass, jlong ctx, jlong commands, jlong offset,
    jlong countBuffer, jlong countOffset, jint maxCommandCount) {
    std::string& err = tlErr;
    err.clear();
    if (!drawIndexedIndirectCount(toCtx(ctx), toObject(commands), offset,
            toObject(countBuffer), countOffset, (UINT)maxCommandCount, err)) {
        logFail("dx12DrawIndexedIndirectCount", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DrawIndirect(
    JNIEnv*, jclass, jlong ctx, jlong commands, jlong offset, jint drawCount) {
    std::string& err = tlErr;
    err.clear();
    if (!drawIndirect(toCtx(ctx), toObject(commands), offset, (UINT)drawCount, err)) {
        logFail("dx12DrawIndirect", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DrawIndexedIndirectBatch(
    JNIEnv* env, jclass, jlong ctx, jintArray indexCounts, jintArray firstIndices,
    jintArray baseVertices, jint drawCount, jint instanceCount, jint firstInstance) {
    if (!env || !indexCounts || !firstIndices || !baseVertices || drawCount <= 0) {
        return JNI_FALSE;
    }
    constexpr jint kStackBatch = 2048;
    jint idxStack[kStackBatch];
    jint firstStack[kStackBatch];
    jint baseStack[kStackBatch];

    jint* idxPtr = idxStack;
    jint* firstPtr = firstStack;
    jint* basePtr = baseStack;
    if (drawCount > kStackBatch) {
        tlIdxCounts.resize((size_t)drawCount);
        tlFirstIndices.resize((size_t)drawCount);
        tlBaseVertices.resize((size_t)drawCount);
        idxPtr = tlIdxCounts.data();
        firstPtr = tlFirstIndices.data();
        basePtr = tlBaseVertices.data();
    }
    env->GetIntArrayRegion(indexCounts, 0, drawCount, idxPtr);
    env->GetIntArrayRegion(firstIndices, 0, drawCount, firstPtr);
    env->GetIntArrayRegion(baseVertices, 0, drawCount, basePtr);

    std::string& err = tlErr;
    err.clear();
    if (!drawIndexedIndirectBatch(toCtx(ctx), idxPtr, firstPtr, basePtr,
            (int)drawCount, (int)instanceCount, (int)firstInstance, err)) {
        if (!err.empty()) {
            logFail("dx12DrawIndexedIndirectBatch", err);
        }
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12MultiDrawIndexed(
    JNIEnv* env, jclass, jlong ctx, jobject drawParameters, jint intOffset,
    jint instanceCount, jint firstInstance, jint drawCount) {
    if (!env || !drawParameters || drawCount <= 0 || intOffset < 0) {
        return JNI_FALSE;
    }
    void* base = env->GetDirectBufferAddress(drawParameters);
    if (!base) {
        return JNI_FALSE;
    }
    const int* params = reinterpret_cast<const int*>(base) + intOffset;
    std::string& err = tlErr;
    err.clear();
    if (!drawMultiIndexedDirect(toCtx(ctx), params, (int)drawCount,
            (int)instanceCount, (int)firstInstance, err)) {
        if (!err.empty()) {
            logFail("dx12MultiDrawIndexed", err);
        }
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DrawIndexedIndirectCbvBatch(
    JNIEnv* env, jclass, jlong ctx, jint cbvRootIdx,
    jlongArray cbvBuffers, jlongArray cbvOffsets,
    jintArray indexCounts, jintArray firstIndices, jintArray baseVertices,
    jint drawCount, jint instanceCount, jint firstInstance) {
    if (!env || cbvRootIdx < 0 || !cbvBuffers || !cbvOffsets
        || !indexCounts || !firstIndices || !baseVertices || drawCount <= 0) {
        return JNI_FALSE;
    }
    constexpr jint kStackBatch = 2048;
    static_assert(sizeof(jlong) == sizeof(Dx12Object*), "jlong and Dx12Object* must both be 8 bytes");
    jlong bufStack[kStackBatch];
    jlong offStack[kStackBatch];
    jint idxStack[kStackBatch];
    jint firstStack[kStackBatch];
    jint baseStack[kStackBatch];

    jlong* bufPtr = bufStack;
    jlong* offPtr = offStack;
    jint* idxPtr = idxStack;
    jint* firstPtr = firstStack;
    jint* basePtr = baseStack;
    if (drawCount > kStackBatch) {
        tlCbvHandles.resize((size_t)drawCount);
        tlCbvOffsets.resize((size_t)drawCount);
        tlIdxCounts.resize((size_t)drawCount);
        tlFirstIndices.resize((size_t)drawCount);
        tlBaseVertices.resize((size_t)drawCount);
        bufPtr = tlCbvHandles.data();
        offPtr = tlCbvOffsets.data();
        idxPtr = tlIdxCounts.data();
        firstPtr = tlFirstIndices.data();
        basePtr = tlBaseVertices.data();
    }
    env->GetLongArrayRegion(cbvBuffers, 0, drawCount, bufPtr);
    env->GetLongArrayRegion(cbvOffsets, 0, drawCount, offPtr);
    env->GetIntArrayRegion(indexCounts, 0, drawCount, idxPtr);
    env->GetIntArrayRegion(firstIndices, 0, drawCount, firstPtr);
    env->GetIntArrayRegion(baseVertices, 0, drawCount, basePtr);

    std::string& err = tlErr;
    err.clear();
    if (!drawIndexedIndirectCbvBatch(toCtx(ctx), (UINT)cbvRootIdx,
            reinterpret_cast<Dx12Object* const*>(bufPtr),
            reinterpret_cast<const long long*>(offPtr),
            idxPtr, firstPtr, basePtr,
            (int)drawCount, (int)instanceCount, (int)firstInstance, err)) {
        if (!err.empty()) {
            logFail("dx12DrawIndexedIndirectCbvBatch", err);
        }
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

}  // extern "C"
