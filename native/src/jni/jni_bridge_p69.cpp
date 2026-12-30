// JNI 桥（P69：compute 管线 / dispatch）。
// 与 Java 侧 com.xgdt.dx12.dx12.Dx12Native 的 native 声明一一对应。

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

Dx12ComputePipeline* toCompute(jlong handle) {
    return reinterpret_cast<Dx12ComputePipeline*>(static_cast<uintptr_t>(handle));
}

void logFail(const char* what, const std::string& err) {
    std::fprintf(stderr, "[dx12] %s: %s\n", what, err.c_str());
}

// 把 Java 平铺的 4 个平行数组（buffer / offset / count / stride）转成绑定数组。
// 小数量（<= 16）直接写入调用方栈数组，避免每帧 heap 分配。
constexpr jsize kStackComputeBindings = 16;

int readBindingsInto(JNIEnv* env, jlongArray buffers,
    jintArray offsets, jintArray counts, jintArray strides,
    ComputeBinding* stackOut, std::vector<ComputeBinding>& vecOut,
    ComputeBinding*& outPtr) {
    outPtr = nullptr;
    if (!buffers || !offsets || !counts || !strides) return 0;
    const jsize n = env->GetArrayLength(buffers);
    if (n <= 0) return 0;
    if (env->GetArrayLength(offsets) < n || env->GetArrayLength(counts) < n ||
        env->GetArrayLength(strides) < n) {
        return 0;
    }
    jlong hStack[kStackComputeBindings];
    jint oStack[kStackComputeBindings];
    jint cStack[kStackComputeBindings];
    jint sStack[kStackComputeBindings];
    std::vector<jlong> hVec;
    std::vector<jint> oVec, cVec, sVec;
    jlong* hPtr = hStack;
    jint* oPtr = oStack;
    jint* cPtr = cStack;
    jint* sPtr = sStack;
    if (n > kStackComputeBindings) {
        hVec.resize((size_t)n);
        oVec.resize((size_t)n);
        cVec.resize((size_t)n);
        sVec.resize((size_t)n);
        vecOut.resize((size_t)n);
        hPtr = hVec.data();
        oPtr = oVec.data();
        cPtr = cVec.data();
        sPtr = sVec.data();
        outPtr = vecOut.data();
    } else {
        outPtr = stackOut;
    }
    env->GetLongArrayRegion(buffers, 0, n, hPtr);
    env->GetIntArrayRegion(offsets, 0, n, oPtr);
    env->GetIntArrayRegion(counts, 0, n, cPtr);
    env->GetIntArrayRegion(strides, 0, n, sPtr);
    for (jsize i = 0; i < n; ++i) {
        outPtr[i].buffer = toObject(hPtr[i]);
        outPtr[i].offset = oPtr[i];
        outPtr[i].count = cPtr[i];
        outPtr[i].stride = sPtr[i];
        outPtr[i].view = nullptr;
    }
    return (int)n;
}

void applyViewOverrides(JNIEnv* env, jlongArray views, ComputeBinding* bindings, int count) {
    if (!views || !bindings || count <= 0) return;
    if (env->GetArrayLength(views) < (jsize)count) return;
    jlong viewStack[kStackComputeBindings];
    std::vector<jlong> viewVec;
    jlong* viewPtr = viewStack;
    if (count > kStackComputeBindings) {
        viewVec.resize((size_t)count);
        viewPtr = viewVec.data();
    }
    env->GetLongArrayRegion(views, 0, (jsize)count, viewPtr);
    for (int i = 0; i < count; ++i) {
        if (viewPtr[i] != 0) {
            bindings[i].view = toObject(viewPtr[i]);
            bindings[i].buffer = nullptr;
        }
    }
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12CreateComputePipeline(
    JNIEnv* env, jclass, jbyteArray cs, jint srvCount, jint uavCount, jint constCount) {
    if (!cs) {
        std::fprintf(stderr, "[dx12] dx12CreateComputePipeline: null source\n");
        return 0;
    }
    const jsize n = env->GetArrayLength(cs);
    std::vector<jbyte> src((size_t)n);
    env->GetByteArrayRegion(cs, 0, n, src.data());
    std::string err;
    Dx12ComputePipeline* p = createComputePipeline(src.data(), (int)n,
        (int)srvCount, (int)uavCount, (int)constCount, err);
    if (!p) {
        logFail("dx12CreateComputePipeline", err);
        // stderr 不会被启动器捕获进日志，这里把原因作为 Java 异常抛出去
        jclass cls = env->FindClass("java/lang/IllegalStateException");
        if (cls) {
            std::string msg = "dx12CreateComputePipeline: " + err;
            env->ThrowNew(cls, msg.c_str());
        }
        return 0;
    }
    return (jlong)(uintptr_t)p;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DestroyComputePipeline(
    JNIEnv*, jclass, jlong pipeline) {
    destroyComputePipeline(toCompute(pipeline));
}

// 返回 null 表示成功，否则为错误描述（Java 侧据此打印/兜底）。
JNIEXPORT jstring JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12DispatchCompute(
    JNIEnv* env, jclass, jlong ctx, jlong pipeline, jintArray constants,
    jlongArray srvBuffers, jintArray srvOffsets, jintArray srvCounts,
    jintArray srvStrides, jlongArray srvViews, jlongArray uavBuffers,
    jintArray uavOffsets, jintArray uavCounts, jintArray uavStrides,
    jlongArray uavViews, jint groupX, jint groupY, jint groupZ) {
    int constStack[kStackComputeBindings];
    std::vector<int> constVec;
    int* constPtr = nullptr;
    int constCount = 0;
    if (constants) {
        const jsize cn = env->GetArrayLength(constants);
        if (cn > 0) {
            if (cn > kStackComputeBindings) {
                constVec.resize((size_t)cn);
                constPtr = constVec.data();
            } else {
                constPtr = constStack;
            }
            env->GetIntArrayRegion(constants, 0, cn, constPtr);
            constCount = (int)cn;
        }
    }
    ComputeBinding srvStack[kStackComputeBindings];
    std::vector<ComputeBinding> srvVec;
    ComputeBinding* srvPtr = nullptr;
    const int srvCount = readBindingsInto(env, srvBuffers, srvOffsets, srvCounts,
        srvStrides, srvStack, srvVec, srvPtr);
    // srvViews / uavViews 与对应 buffers 按索引对齐：非 0 项表示该槽位改绑纹理视图
    // （SRV = HZB 深度图/只读纹理，UAV = RWTexture2D 输出目标），buffer 侧 count/stride 可填 0。
    applyViewOverrides(env, srvViews, srvPtr, srvCount);
    ComputeBinding uavStack[kStackComputeBindings];
    std::vector<ComputeBinding> uavVec;
    ComputeBinding* uavPtr = nullptr;
    const int uavCount = readBindingsInto(env, uavBuffers, uavOffsets, uavCounts,
        uavStrides, uavStack, uavVec, uavPtr);
    applyViewOverrides(env, uavViews, uavPtr, uavCount);

    Dx12ComputePipeline* p = toCompute(pipeline);
    if (!p) {
        return env->NewStringUTF("dx12DispatchCompute: null pipeline");
    }
    if (srvCount != p->srvCount || uavCount != p->uavCount) {
        return env->NewStringUTF(
            "dx12DispatchCompute: binding count mismatch");
    }
    std::string err;
    if (!dispatchCompute(toCtx(ctx), p,
            constCount > 0 ? constPtr : nullptr, constCount,
            srvCount > 0 ? srvPtr : nullptr, srvCount,
            uavCount > 0 ? uavPtr : nullptr, uavCount,
            (int)groupX, (int)groupY, (int)groupZ, err)) {
        logFail("dx12DispatchCompute", err);
        return env->NewStringUTF(err.c_str());
    }
    return nullptr;
}

}  // extern "C"
