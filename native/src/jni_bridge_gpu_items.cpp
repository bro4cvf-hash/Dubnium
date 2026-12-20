// JNI bridge for com.xgdt.dx12.dx12.Dx12GpuItemsNative.
#include <jni.h>

#include <cstdint>
#include <cstring>

#include "dx12_device.h"
#include "dx12_gpu_items.h"

namespace gi = dx12mc::gpu_items;

namespace {

dx12mc::CommandContext* toCtx(jlong handle) {
    return reinterpret_cast<dx12mc::CommandContext*>(static_cast<uintptr_t>(handle));
}

dx12mc::Dx12Object* toObj(jlong handle) {
    return reinterpret_cast<dx12mc::Dx12Object*>(static_cast<uintptr_t>(handle));
}

const uint8_t* directBufferPtr(JNIEnv* env, jobject buf, jint offset, jlong& outCap) {
    outCap = 0;
    if (!buf || offset < 0) return nullptr;
    void* ptr = env->GetDirectBufferAddress(buf);
    if (!ptr) return nullptr;
    jlong cap = env->GetDirectBufferCapacity(buf);
    if (cap < 0 || offset > cap) return nullptr;
    outCap = cap - offset;
    return static_cast<const uint8_t*>(ptr) + offset;
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_init(
    JNIEnv*, jclass, jint maxVerts, jint maxIndices, jint maxInstances) {
    uint32_t mv = (maxVerts > 0) ? static_cast<uint32_t>(maxVerts) : gi::kDefaultMaxVerts;
    uint32_t mi = (maxIndices > 0) ? static_cast<uint32_t>(maxIndices) : gi::kDefaultMaxIndices;
    uint32_t mn = (maxInstances > 0) ? static_cast<uint32_t>(maxInstances) : gi::kDefaultMaxInstances;
    return gi::init(mv, mi, mn) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_shutdown(
    JNIEnv*, jclass) {
    gi::shutdown();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_isReady(
    JNIEnv*, jclass) {
    return gi::isReady() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_beginFrame(
    JNIEnv*, jclass) {
    gi::beginFrame();
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_allocMesh(
    JNIEnv* env, jclass, jint vertCount, jint idxCount, jlongArray outOffsets) {
    if (vertCount <= 0 || idxCount <= 0) return -1;
    uint32_t baseVertex = 0;
    uint32_t baseIndex = 0;
    int rc = gi::allocMesh(
        static_cast<uint32_t>(vertCount),
        static_cast<uint32_t>(idxCount),
        &baseVertex,
        &baseIndex);
    if (rc == 0 && outOffsets && env->GetArrayLength(outOffsets) >= 2) {
        jlong vals[2] = { static_cast<jlong>(baseVertex), static_cast<jlong>(baseIndex) };
        env->SetLongArrayRegion(outOffsets, 0, 2, vals);
    }
    return static_cast<jint>(rc);
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_uploadMesh(
    JNIEnv* env, jclass,
    jobject vertBuf, jint vertSrcOffset, jint baseVertex, jint vertCount,
    jobject idxBuf, jint idxSrcOffset, jint baseIndex, jint idxCount) {
    const gi::GpuItemVertex* vertPtr = nullptr;
    if (vertCount > 0) {
        jlong avail = 0;
        const uint8_t* ptr = directBufferPtr(env, vertBuf, vertSrcOffset, avail);
        jlong needed = static_cast<jlong>(vertCount) * static_cast<jlong>(sizeof(gi::GpuItemVertex));
        if (!ptr || avail < needed) return JNI_FALSE;
        vertPtr = reinterpret_cast<const gi::GpuItemVertex*>(ptr);
    }

    const uint32_t* idxPtr = nullptr;
    if (idxCount > 0) {
        jlong avail = 0;
        const uint8_t* ptr = directBufferPtr(env, idxBuf, idxSrcOffset, avail);
        jlong needed = static_cast<jlong>(idxCount) * static_cast<jlong>(sizeof(uint32_t));
        if (!ptr || avail < needed) return JNI_FALSE;
        idxPtr = reinterpret_cast<const uint32_t*>(ptr);
    }

    return gi::uploadMesh(
        vertPtr,
        (baseVertex >= 0) ? static_cast<uint32_t>(baseVertex) : 0u,
        (vertCount > 0) ? static_cast<uint32_t>(vertCount) : 0u,
        idxPtr,
        (baseIndex >= 0) ? static_cast<uint32_t>(baseIndex) : 0u,
        (idxCount > 0) ? static_cast<uint32_t>(idxCount) : 0u) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_freeMesh(
    JNIEnv*, jclass, jint baseVertex, jint vertCount, jint baseIndex, jint idxCount) {
    gi::freeMesh(
        (baseVertex >= 0) ? static_cast<uint32_t>(baseVertex) : 0u,
        (vertCount > 0) ? static_cast<uint32_t>(vertCount) : 0u,
        (baseIndex >= 0) ? static_cast<uint32_t>(baseIndex) : 0u,
        (idxCount > 0) ? static_cast<uint32_t>(idxCount) : 0u);
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_flushUploads(
    JNIEnv*, jclass, jlong ctx) {
    return gi::flushUploads(toCtx(ctx)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_setFrameUniforms(
    JNIEnv* env, jclass, jlong ctx, jobject buf, jint srcOffset) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || avail < static_cast<jlong>(sizeof(gi::GpuItemFrameUniforms))) return JNI_FALSE;
    gi::GpuItemFrameUniforms u{};
    std::memcpy(&u, ptr, sizeof(gi::GpuItemFrameUniforms));
    return gi::setFrameUniforms(toCtx(ctx), u) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuItemsNative_renderPass(
    JNIEnv* env, jclass, jlong ctx, jint pass,
    jobject instBuf, jint srcOffset, jint count,
    jlong atlasTexHandle, jlong lightmapTexHandle,
    jboolean hasDepth, jboolean flipY,
    jint width, jint height) {
    if (count <= 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, instBuf, srcOffset, avail);
    if (!ptr) return JNI_FALSE;
    jlong needed = static_cast<jlong>(count) * static_cast<jlong>(sizeof(gi::GpuItemInstance));
    if (avail < needed) return JNI_FALSE;

    uint32_t w = (width > 0) ? static_cast<uint32_t>(width) : 0u;
    uint32_t h = (height > 0) ? static_cast<uint32_t>(height) : 0u;
    return gi::renderPass(
        toCtx(ctx),
        static_cast<int>(pass),
        reinterpret_cast<const gi::GpuItemInstance*>(ptr),
        static_cast<uint32_t>(count),
        toObj(atlasTexHandle),
        toObj(lightmapTexHandle),
        hasDepth == JNI_TRUE,
        flipY == JNI_TRUE,
        w, h) ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
