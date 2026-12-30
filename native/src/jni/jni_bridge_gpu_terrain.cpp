// JNI bridge for com.xgdt.dx12.dx12.Dx12GpuTerrainNative.
#include <jni.h>

#include <cstdint>
#include <cstring>
#include <string>

#include "dx12_device.h"
#include "dx12_gpu_terrain.h"

namespace gt = dx12mc::gpu_terrain;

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

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_init(
    JNIEnv*, jclass, jint maxVertices, jint maxSections, jboolean use20ByteVerts) {
    return gt::init(maxVertices, maxSections, use20ByteVerts == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_shutdown(
    JNIEnv*, jclass) {
    gt::shutdown();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_isReady(
    JNIEnv*, jclass) {
    return gt::isReady() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_getMeshShaderTier(
    JNIEnv*, jclass) {
    return static_cast<jint>(gt::getMeshShaderTier());
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_getRaytracingTier(
    JNIEnv*, jclass) {
    return static_cast<jint>(gt::getRaytracingTier());
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_allocVertices(
    JNIEnv*, jclass, jint count) {
    return static_cast<jint>(gt::allocVertices(count));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_freeVertices(
    JNIEnv*, jclass, jint offset, jint count) {
    gt::freeVertices(offset, count);
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_uploadVertices(
    JNIEnv* env, jclass, jobject buf, jint srcOffset, jint dstVertexOffset, jint vertexCount) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || vertexCount < 0) return JNI_FALSE;
    return gt::uploadVertices(ptr, static_cast<size_t>(avail), dstVertexOffset, vertexCount)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_updateSection(
    JNIEnv* env, jclass, jint sectionIdx, jobject buf, jint srcOffset) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || avail < static_cast<jlong>(sizeof(gt::GpuSectionDesc))) return JNI_FALSE;
    gt::GpuSectionDesc desc{};
    std::memcpy(&desc, ptr, sizeof(gt::GpuSectionDesc));
    return gt::updateSection(sectionIdx, desc) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_removeSection(
    JNIEnv*, jclass, jint sectionIdx) {
    gt::removeSection(sectionIdx);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_flushUploads(
    JNIEnv*, jclass, jlong ctx) {
    gt::flushUploads(toCtx(ctx));
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_setFrameUniforms(
    JNIEnv* env, jclass, jlong ctx, jobject buf, jint srcOffset) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || avail < static_cast<jlong>(sizeof(gt::GpuFrameUniforms))) return JNI_FALSE;
    gt::GpuFrameUniforms u{};
    std::memcpy(&u, ptr, sizeof(gt::GpuFrameUniforms));
    return gt::setFrameUniforms(toCtx(ctx), u) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_setGraphVisBits(
    JNIEnv* env, jclass, jlong ctx, jobject buf, jint srcOffset, jint wordCount) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || wordCount <= 0 || avail < static_cast<jlong>(wordCount) * 4) return JNI_FALSE;
    return gt::setGraphVisBits(toCtx(ctx), reinterpret_cast<const uint32_t*>(ptr),
        static_cast<uint32_t>(wordCount)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_buildHiZ(
    JNIEnv*, jclass, jlong ctx, jlong depthTexHandle, jint depthWidth, jint depthHeight) {
    gt::buildHiZ(toCtx(ctx), toObj(depthTexHandle), depthWidth, depthHeight);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_dispatchCull(
    JNIEnv*, jclass, jlong ctx, jint maxSectionCount) {
    gt::dispatchCull(toCtx(ctx), maxSectionCount);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_renderPass(
    JNIEnv*, jclass, jlong ctx, jint pass,
    jlong atlasViewHandle, jlong lightmapViewHandle, jlong samplerHandle,
    jboolean hasDepth, jboolean flipY, jint width, jint height) {
    gt::renderPass(toCtx(ctx), pass,
        toObj(atlasViewHandle), toObj(lightmapViewHandle), toObj(samplerHandle),
        hasDepth == JNI_TRUE, flipY == JNI_TRUE, width, height);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_renderSolidAndCutout(
    JNIEnv*, jclass, jlong ctx,
    jlong atlasViewHandle, jlong lightmapViewHandle, jlong samplerHandle,
    jboolean hasDepth, jboolean flipY, jint width, jint height) {
    gt::renderSolidAndCutout(toCtx(ctx),
        toObj(atlasViewHandle), toObj(lightmapViewHandle), toObj(samplerHandle),
        hasDepth == JNI_TRUE, flipY == JNI_TRUE, width, height);
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_isTwoPhaseHiZSupported(
    JNIEnv*, jclass) {
    return gt::isTwoPhaseHiZSupported() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_renderPhase1Solid(
    JNIEnv*, jclass, jlong ctx,
    jlong atlasViewHandle, jlong lightmapViewHandle, jlong samplerHandle,
    jboolean hasDepth, jboolean flipY, jint width, jint height) {
    gt::renderPhase1Solid(toCtx(ctx),
        toObj(atlasViewHandle), toObj(lightmapViewHandle), toObj(samplerHandle),
        hasDepth == JNI_TRUE, flipY == JNI_TRUE, width, height);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_renderPhase2SolidAndCutout(
    JNIEnv*, jclass, jlong ctx,
    jlong atlasViewHandle, jlong lightmapViewHandle, jlong samplerHandle,
    jboolean hasDepth, jboolean flipY, jint width, jint height) {
    gt::renderPhase2SolidAndCutout(toCtx(ctx),
        toObj(atlasViewHandle), toObj(lightmapViewHandle), toObj(samplerHandle),
        hasDepth == JNI_TRUE, flipY == JNI_TRUE, width, height);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_renderTranslucent(
    JNIEnv*, jclass, jlong ctx,
    jlong atlasViewHandle, jlong lightmapViewHandle, jlong samplerHandle,
    jboolean hasDepth, jboolean flipY, jint width, jint height) {
    gt::renderTranslucent(toCtx(ctx),
        toObj(atlasViewHandle), toObj(lightmapViewHandle), toObj(samplerHandle),
        hasDepth == JNI_TRUE, flipY == JNI_TRUE, width, height);
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_getArenaUsedVertices(
    JNIEnv*, jclass) {
    return static_cast<jint>(gt::getArenaUsedVertices());
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_getArenaCapacityVertices(
    JNIEnv*, jclass) {
    return static_cast<jint>(gt::getArenaCapacityVertices());
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_getActiveSectionCount(
    JNIEnv*, jclass) {
    return static_cast<jint>(gt::getActiveSectionCount());
}

JNIEXPORT jstring JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuTerrainNative_getLastError(
    JNIEnv* env, jclass) {
    const std::string& err = gt::getLastError();
    return env->NewStringUTF(err.c_str());
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12GpuTerrainRenderShadow(
    JNIEnv* env, jclass, jlong ctx, jobject frameCbBuf, jint frameCbOffset,
    jlong atlasViewHandle, jint res, jint distortMode, jfloat distortBias, jfloat zScale) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, frameCbBuf, frameCbOffset, avail);
    if (!ptr || avail < static_cast<jlong>(sizeof(gt::GpuFrameUniforms))) return 0;
    return static_cast<jlong>(gt::renderShadowMap(
        toCtx(ctx), ptr, toObj(atlasViewHandle), res, distortMode, distortBias, zScale));
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12Native_dx12GpuTerrainGetShadowView(
    JNIEnv*, jclass) {
    return static_cast<jlong>(gt::getShadowViewHandle());
}

}  // extern "C"
