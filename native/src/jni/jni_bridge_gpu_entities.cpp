// JNI bridge for com.xgdt.dx12.dx12.Dx12GpuEntitiesNative.
#include <jni.h>

#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "dx12_device.h"
#include "dx12_gpu_entities.h"

namespace ge = dx12mc::gpu_entities;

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

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_init(
    JNIEnv*, jclass, jint maxArenaVertices, jint maxArenaIndices, jint maxInstances, jint maxShadows) {
    return ge::init(maxArenaVertices, maxArenaIndices, maxInstances, maxShadows) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_shutdown(
    JNIEnv*, jclass) {
    ge::shutdown();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_isReady(
    JNIEnv*, jclass) {
    return ge::isReady() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_allocMesh(
    JNIEnv* env, jclass, jint vertexCount, jint indexCount, jlongArray outOffsets) {
    int64_t vOff = -1;
    int64_t iOff = -1;
    int rc = ge::allocMesh(vertexCount, indexCount, &vOff, &iOff);
    if (rc == 0 && outOffsets && env->GetArrayLength(outOffsets) >= 2) {
        jlong vals[2] = { static_cast<jlong>(vOff), static_cast<jlong>(iOff) };
        env->SetLongArrayRegion(outOffsets, 0, 2, vals);
    }
    return static_cast<jint>(rc);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_freeMesh(
    JNIEnv*, jclass, jint vertexOffset, jint vertexCount, jint indexOffset, jint indexCount) {
    ge::freeMesh(vertexOffset, vertexCount, indexOffset, indexCount);
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_uploadMesh(
    JNIEnv* env, jclass,
    jobject vertBuf, jint vertSrcOffset, jint dstVertexOffset, jint vertexCount,
    jobject idxBuf, jint idxSrcOffset, jint dstIndexOffset, jint indexCount) {
    jlong vertAvail = 0;
    const uint8_t* vertPtr = (vertexCount > 0)
        ? directBufferPtr(env, vertBuf, vertSrcOffset, vertAvail)
        : nullptr;
    if (vertexCount > 0 && !vertPtr) return JNI_FALSE;

    jlong idxAvail = 0;
    const uint8_t* idxPtr = (indexCount > 0)
        ? directBufferPtr(env, idxBuf, idxSrcOffset, idxAvail)
        : nullptr;
    if (indexCount > 0 && !idxPtr) return JNI_FALSE;

    return ge::uploadMesh(vertPtr, static_cast<size_t>(vertAvail), dstVertexOffset, vertexCount,
                          idxPtr, static_cast<size_t>(idxAvail), dstIndexOffset, indexCount)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_flushMeshUploads(
    JNIEnv*, jclass, jlong ctx) {
    ge::flushMeshUploads(toCtx(ctx));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_prepareFrame(
    JNIEnv*, jclass, jlong ctx, jlong lightmapViewHandle, jlong shadowTexViewHandle) {
    ge::prepareFrame(toCtx(ctx), toObj(lightmapViewHandle), toObj(shadowTexViewHandle));
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_registerSkin(
    JNIEnv*, jclass, jlong texViewHandle) {
    return static_cast<jint>(ge::registerSkin(toObj(texViewHandle)));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_unregisterSkin(
    JNIEnv*, jclass, jint skinIndex) {
    ge::unregisterSkin(skinIndex);
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_syncMeshesRange(
    JNIEnv* env, jclass, jobject buf, jint srcOffset, jint dstStart, jint count) {
    if (count <= 0) return JNI_TRUE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || avail < static_cast<jlong>(count) * static_cast<jlong>(sizeof(ge::GpuEntityMeshDesc))) return JNI_FALSE;
    return ge::syncMeshesRange(reinterpret_cast<const ge::GpuEntityMeshDesc*>(ptr), dstStart, count) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_syncSpritesRange(
    JNIEnv* env, jclass, jobject buf, jint srcOffset, jint dstStart, jint count) {
    if (count <= 0) return JNI_TRUE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || avail < static_cast<jlong>(count) * static_cast<jlong>(sizeof(ge::GpuEntitySprite))) return JNI_FALSE;
    return ge::syncSpritesRange(reinterpret_cast<const ge::GpuEntitySprite*>(ptr), dstStart, count) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_setFrameUniforms(
    JNIEnv* env, jclass, jlong ctx, jobject buf, jint srcOffset) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || avail < static_cast<jlong>(sizeof(ge::GpuEntityFrameUniforms))) return JNI_FALSE;
    ge::GpuEntityFrameUniforms u{};
    std::memcpy(&u, ptr, sizeof(ge::GpuEntityFrameUniforms));
    return ge::setFrameUniforms(toCtx(ctx), u) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_renderParts(
    JNIEnv* env, jclass, jlong ctx, jint passMode,
    jobject instBuf, jint srcOffset, jint instanceCount,
    jlong lightmapViewHandle, jboolean hasDepth, jboolean flipY, jint width, jint height) {
    if (instanceCount <= 0) return;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, instBuf, srcOffset, avail);
    if (!ptr) return;
    jlong needed = static_cast<jlong>(instanceCount) * static_cast<jlong>(sizeof(ge::GpuEntityPartInstance));
    if (avail < needed) return;

    ge::renderParts(toCtx(ctx), passMode,
        reinterpret_cast<const ge::GpuEntityPartInstance*>(ptr), instanceCount,
        toObj(lightmapViewHandle), hasDepth == JNI_TRUE, flipY == JNI_TRUE, width, height);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_renderShadows(
    JNIEnv* env, jclass, jlong ctx,
    jobject shadowBuf, jint srcOffset, jint shadowCount,
    jlong shadowTexViewHandle, jboolean hasDepth, jboolean flipY, jint width, jint height) {
    if (shadowCount <= 0) return;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, shadowBuf, srcOffset, avail);
    if (!ptr) return;
    jlong needed = static_cast<jlong>(shadowCount) * static_cast<jlong>(sizeof(ge::GpuShadowInstance));
    if (avail < needed) return;

    ge::renderShadows(toCtx(ctx),
        reinterpret_cast<const ge::GpuShadowInstance*>(ptr), shadowCount,
        toObj(shadowTexViewHandle), hasDepth == JNI_TRUE, flipY == JNI_TRUE, width, height);
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_getActiveSkinCount(
    JNIEnv*, jclass) {
    return static_cast<jint>(ge::getActiveSkinCount());
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_getArenaUsedVertices(
    JNIEnv*, jclass) {
    return static_cast<jint>(ge::getArenaUsedVertices());
}

JNIEXPORT jstring JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuEntitiesNative_getLastError(
    JNIEnv* env, jclass) {
    const std::string& err = ge::getLastError();
    return env->NewStringUTF(err.c_str());
}

// Returns:
//   1  -> sorted records written to dstBuf (caller should swap src/dst)
//   0  -> srcBuf was already sorted descending (dstBuf untouched, no swap needed)
//  -1  -> invalid arguments or capacity check failed (caller should fall back to Java)
JNIEXPORT jint JNICALL Java_com_xgdt_dx12_entity_GpuEntityManager_sortTranslucentNative(
    JNIEnv* env, jclass, jobject srcBuf, jobject dstBuf, jint count) {
    if (!srcBuf || !dstBuf || count < 0) return -1;
    void* srcPtr = env->GetDirectBufferAddress(srcBuf);
    void* dstPtr = env->GetDirectBufferAddress(dstBuf);
    if (!srcPtr || !dstPtr) return -1;
    jlong srcCap = env->GetDirectBufferCapacity(srcBuf);
    jlong dstCap = env->GetDirectBufferCapacity(dstBuf);
    if (srcCap < 0 || dstCap < 0) return -1;

    bool alreadySorted = false;
    bool ok = ge::sortTranslucentBackToFront(
        static_cast<const uint8_t*>(srcPtr), static_cast<size_t>(srcCap),
        static_cast<uint8_t*>(dstPtr), static_cast<size_t>(dstCap),
        static_cast<int>(count),
        &alreadySorted);
    if (!ok) return -1;
    return alreadySorted ? 0 : 1;
}

}  // extern "C"
