// JNI bridge for com.xgdt.dx12.dx12.Dx12FrameGraphNative.
// Folded into dx12_scene; forwards directly to dx12mc::scene::*.
#include <jni.h>

#include <cstdint>

#include "dx12_device.h"
#include "dx12_scene.h"

namespace sc = dx12mc::scene;

namespace {

dx12mc::CommandContext* toCtx(jlong handle) {
    return reinterpret_cast<dx12mc::CommandContext*>(static_cast<uintptr_t>(handle));
}

dx12mc::Dx12Object* toObj(jlong handle) {
    return reinterpret_cast<dx12mc::Dx12Object*>(static_cast<uintptr_t>(handle));
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12FrameGraphNative_runPrologue(
    JNIEnv*, jclass, jlong ctx, jlong depthTexHandle, jint depthW, jint depthH,
    jint maxSectionCount, jboolean flushTerrain, jboolean flushEntities, jboolean flushItems) {
    sc::FramePrologueParams params{};
    params.depthTex = toObj(depthTexHandle);
    params.depthW = static_cast<int>(depthW);
    params.depthH = static_cast<int>(depthH);
    params.maxSectionCount = static_cast<int>(maxSectionCount);
    params.flushTerrainUploads = (flushTerrain == JNI_TRUE);
    params.flushEntityUploads = (flushEntities == JNI_TRUE);
    params.flushItemUploads = (flushItems == JNI_TRUE);
    return sc::runPrologue(toCtx(ctx), params) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12FrameGraphNative_renderTerrainOpaque(
    JNIEnv*, jclass, jlong ctx, jlong atlasView, jlong lightmapView, jlong samplerObj,
    jboolean hasDepth, jboolean flipY, jint width, jint height) {
    return sc::renderTerrainOpaquePhase(
        toCtx(ctx), toObj(atlasView), toObj(lightmapView), toObj(samplerObj),
        hasDepth == JNI_TRUE, flipY == JNI_TRUE,
        static_cast<int>(width), static_cast<int>(height)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12FrameGraphNative_renderTerrainTranslucent(
    JNIEnv*, jclass, jlong ctx, jlong atlasView, jlong lightmapView, jlong samplerObj,
    jboolean hasDepth, jboolean flipY, jint width, jint height) {
    return sc::renderTerrainTranslucentPhase(
        toCtx(ctx), toObj(atlasView), toObj(lightmapView), toObj(samplerObj),
        hasDepth == JNI_TRUE, flipY == JNI_TRUE,
        static_cast<int>(width), static_cast<int>(height)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlongArray JNICALL Java_com_xgdt_dx12_dx12_Dx12FrameGraphNative_getStats(
    JNIEnv* env, jclass) {
    uint64_t prologueCalls = 0;
    uint64_t opaqueCalls = 0;
    uint64_t translucentCalls = 0;
    sc::getFrameGraphStats(&prologueCalls, &opaqueCalls, &translucentCalls);

    jlong values[3] = {
        static_cast<jlong>(prologueCalls),
        static_cast<jlong>(opaqueCalls),
        static_cast<jlong>(translucentCalls),
    };
    jlongArray arr = env->NewLongArray(3);
    if (!arr) {
        return nullptr;
    }
    env->SetLongArrayRegion(arr, 0, 3, values);
    return arr;
}

}  // extern "C"
