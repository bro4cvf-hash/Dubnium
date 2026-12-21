// Internal helpers shared across jni_bridge_p33*.cpp translation units.
#pragma once

#include <jni.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <vector>

#include "dx12_async_bundle.h"
#include "dx12_async_descriptor.h"
#include "dx12_async_executor.h"
#include "dx12_async_fence.h"
#include "dx12_device.h"

namespace dx12mc_jni_p33 {

template <typename T>
inline T* toPtr(jlong handle) {
    return reinterpret_cast<T*>(static_cast<uintptr_t>(handle));
}

inline void logFail(const char* what) {
    std::fprintf(stderr, "[dx12] %s failed\n", what);
}

// P57：批量 JNI 数组的只读 RAII 守卫（Get 于构造，Release(JNI_ABORT) 于析构），
// 避免 14 组 Get/Release 的样板代码在错误分支泄漏。
struct JIntArrayRO {
    JNIEnv* env; jintArray arr; jint* p;
    JIntArrayRO(JNIEnv* e, jintArray a)
        : env(e), arr(a), p(a ? e->GetIntArrayElements(a, nullptr) : nullptr) {}
    ~JIntArrayRO() { if (p) env->ReleaseIntArrayElements(arr, p, JNI_ABORT); }
};

struct JLongArrayRO {
    JNIEnv* env; jlongArray arr; jlong* p;
    JLongArrayRO(JNIEnv* e, jlongArray a)
        : env(e), arr(a), p(a ? e->GetLongArrayElements(a, nullptr) : nullptr) {}
    ~JLongArrayRO() { if (p) env->ReleaseLongArrayElements(arr, p, JNI_ABORT); }
};

inline D3D12_GPU_VIRTUAL_ADDRESS cachedGpuVA(const dx12mc::Dx12Object* obj) {
    return obj->gpuVA != 0 ? obj->gpuVA : obj->resource->GetGPUVirtualAddress();
}

inline D3D12_RESOURCE_STATES bufferInitialState(D3D12_HEAP_TYPE heap) {
    switch (heap) {
        case D3D12_HEAP_TYPE_UPLOAD:   return D3D12_RESOURCE_STATE_GENERIC_READ;
        case D3D12_HEAP_TYPE_READBACK: return D3D12_RESOURCE_STATE_COPY_DEST;
        default:                       return D3D12_RESOURCE_STATE_COMMON;
    }
}

struct JavaCallbackCtx {
    jobject globalRef = nullptr;
    jmethodID mid = nullptr;
    std::atomic<bool> fired{false};
};

bool writeDescriptorsBatch(dx12mc::PartitionedDescriptorAllocator* a,
    UINT dstBaseSlot, const D3D12_CPU_DESCRIPTOR_HANDLE* srcHandles, UINT count);
bool ensureJvm(JNIEnv* env);
jmethodID ensureFenceCallbackMid(JNIEnv* env, jobject callback);
void invokeJavaFenceCallback(JavaCallbackCtx* ctx, jlong fenceValue, bool success);

}  // namespace dx12mc_jni_p33
