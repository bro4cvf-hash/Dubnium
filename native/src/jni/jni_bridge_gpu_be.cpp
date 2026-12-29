// JNI bridge for com.xgdt.dx12.dx12.Dx12GpuBlockEntitiesNative.
#include <jni.h>

#include <cstdint>
#include <cstring>
#include <string>

#include "dx12_device.h"
#include "dx12_gpu_be.h"

namespace gbe = dx12mc::gpu_be;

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

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_init(
    JNIEnv*, jclass, jint maxInstances) {
    return gbe::init(maxInstances) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_shutdown(
    JNIEnv*, jclass) {
    gbe::shutdown();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_isReady(
    JNIEnv*, jclass) {
    return gbe::isReady() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_syncBasesRange(
    JNIEnv* env, jclass, jobject buf, jint byteOffset, jint dstStart, jint count) {
    if (count <= 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, byteOffset, avail);
    if (!ptr || avail < static_cast<jlong>(count) * static_cast<jlong>(sizeof(gbe::GpuBeBasis))) {
        return JNI_FALSE;
    }
    return gbe::syncBasesRange(reinterpret_cast<const gbe::GpuBeBasis*>(ptr), dstStart, count)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_syncMeshesRange(
    JNIEnv* env, jclass, jobject buf, jint byteOffset, jint dstStart, jint count) {
    if (count <= 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, byteOffset, avail);
    if (!ptr || avail < static_cast<jlong>(count) * static_cast<jlong>(sizeof(gbe::GpuBeMeshDesc))) {
        return JNI_FALSE;
    }
    return gbe::syncMeshesRange(reinterpret_cast<const gbe::GpuBeMeshDesc*>(ptr), dstStart, count)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_syncSpritesRange(
    JNIEnv* env, jclass, jobject buf, jint byteOffset, jint dstStart, jint count) {
    if (count <= 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, byteOffset, avail);
    if (!ptr || avail < static_cast<jlong>(count) * static_cast<jlong>(sizeof(gbe::GpuBeSprite))) {
        return JNI_FALSE;
    }
    return gbe::syncSpritesRange(reinterpret_cast<const gbe::GpuBeSprite*>(ptr), dstStart, count)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_uploadSection(
    JNIEnv* env, jclass, jlong sectionKey, jint ox, jint oy, jint oz, jint passMode,
    jfloat minX, jfloat minY, jfloat minZ, jfloat maxX, jfloat maxY, jfloat maxZ,
    jobject instBuf, jint byteOffset, jint instanceCount) {
    if (instanceCount <= 0) {
        gbe::removeSection(static_cast<uint64_t>(sectionKey));
        return JNI_FALSE;
    }
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, instBuf, byteOffset, avail);
    if (!ptr || avail < static_cast<jlong>(instanceCount) * static_cast<jlong>(sizeof(gbe::GpuBeInstance))) {
        return JNI_FALSE;
    }
    return gbe::uploadSection(static_cast<uint64_t>(sectionKey), ox, oy, oz, passMode,
        minX, minY, minZ, maxX, maxY, maxZ,
        reinterpret_cast<const gbe::GpuBeInstance*>(ptr), instanceCount) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_removeSection(
    JNIEnv*, jclass, jlong sectionKey) {
    gbe::removeSection(static_cast<uint64_t>(sectionKey));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_clearSections(
    JNIEnv*, jclass) {
    gbe::clearSections();
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_flushUploads(
    JNIEnv*, jclass, jlong ctx) {
    gbe::flushUploads(toCtx(ctx));
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_hasPendingUploads(
    JNIEnv*, jclass) {
    return gbe::hasPendingUploads() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_setFrameUniforms(
    JNIEnv* env, jclass, jlong ctx, jobject buf, jint byteOffset) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, byteOffset, avail);
    if (!ptr || avail < static_cast<jlong>(sizeof(gbe::GpuBeFrameUniforms))) return JNI_FALSE;
    gbe::GpuBeFrameUniforms u{};
    std::memcpy(&u, ptr, sizeof(gbe::GpuBeFrameUniforms));
    return gbe::setFrameUniforms(toCtx(ctx), u) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_prepareAndCull(
    JNIEnv*, jclass, jlong cmdCtx, jdouble camX, jdouble camY, jdouble camZ,
    jlong lightmapViewHandle, jboolean hasDepth, jboolean flipY, jboolean enableHiZ,
    jfloat maxDistBlocks) {
    return gbe::prepareAndCull(toCtx(cmdCtx), camX, camY, camZ, toObj(lightmapViewHandle),
        hasDepth == JNI_TRUE, flipY == JNI_TRUE, enableHiZ == JNI_TRUE,
        maxDistBlocks) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_drawPrepared(
    JNIEnv*, jclass, jlong cmdCtx, jboolean hasDepth, jint width, jint height) {
    gbe::drawPrepared(toCtx(cmdCtx), hasDepth == JNI_TRUE, width, height);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_cullAndRender(
    JNIEnv*, jclass, jlong cmdCtx, jdouble camX, jdouble camY, jdouble camZ,
    jlong lightmapViewHandle, jboolean hasDepth, jboolean flipY, jboolean enableHiZ,
    jfloat maxDistBlocks, jint width, jint height) {
    gbe::cullAndRender(toCtx(cmdCtx), camX, camY, camZ, toObj(lightmapViewHandle),
        hasDepth == JNI_TRUE, flipY == JNI_TRUE, enableHiZ == JNI_TRUE,
        maxDistBlocks, width, height);
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_getSectionCount(
    JNIEnv*, jclass) { return static_cast<jint>(gbe::getSectionCount()); }

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_getDrawRangeCount(
    JNIEnv*, jclass) { return static_cast<jint>(gbe::getDrawRangeCount()); }

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_getInstanceCount(
    JNIEnv*, jclass) { return static_cast<jint>(gbe::getInstanceCount()); }

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_getBasisCount(
    JNIEnv*, jclass) { return static_cast<jint>(gbe::getBasisCount()); }

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_getMeshCount(
    JNIEnv*, jclass) { return static_cast<jint>(gbe::getMeshCount()); }

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_getSpriteCount(
    JNIEnv*, jclass) { return static_cast<jint>(gbe::getSpriteCount()); }

JNIEXPORT jstring JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuBlockEntitiesNative_getLastError(
    JNIEnv* env, jclass) {
    const std::string& err = gbe::getLastError();
    return env->NewStringUTF(err.c_str());
}

}  // extern "C"
