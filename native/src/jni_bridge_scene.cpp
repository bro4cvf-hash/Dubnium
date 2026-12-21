// JNI bridge for com.xgdt.dx12.dx12.Dx12SceneNative (Phase 3A).
#include <jni.h>

#include <cstdint>
#include <string>

#include "dx12_device.h"
#include "dx12_scene.h"

namespace sc = dx12mc::scene;

namespace {

dx12mc::CommandContext* toCtx(jlong handle) {
    return reinterpret_cast<dx12mc::CommandContext*>(static_cast<uintptr_t>(handle));
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_init(
    JNIEnv*, jclass, jint maxVertices, jint maxSections, jint maxInstances,
    jboolean use20ByteVerts) {
    return sc::init(maxVertices, maxSections, maxInstances, use20ByteVerts == JNI_TRUE)
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_shutdown(
    JNIEnv*, jclass) {
    sc::shutdown();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_isReady(
    JNIEnv*, jclass) {
    return sc::isReady() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_isGpuUploadHeap(
    JNIEnv*, jclass) {
    return sc::isGpuUploadHeap() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_isAsyncCopyQueueActive(
    JNIEnv*, jclass) {
    return sc::isAsyncCopyQueueActive() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_getVertexStrideBytes(
    JNIEnv*, jclass) {
    return static_cast<jint>(sc::getVertexStrideBytes());
}

JNIEXPORT jobject JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_mapDynamicRing(
    JNIEnv* env, jclass) {
    void* ptr = sc::getDynamicRingPtr();
    if (!ptr) return nullptr;
    return env->NewDirectByteBuffer(ptr, static_cast<jlong>(sc::kSceneFrameRingTotalBytes));
}

JNIEXPORT jobject JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_mapStaticUploadSlab(
    JNIEnv* env, jclass) {
    void* ptr = sc::getStaticUploadSlabPtr();
    if (!ptr) return nullptr;
    return env->NewDirectByteBuffer(ptr, static_cast<jlong>(sc::kSceneStaticSlabTotalBytes));
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_getDynamicSlotBytes(
    JNIEnv*, jclass) {
    return static_cast<jint>(sc::getDynamicSlotBytes());
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_getStaticSlabSlotBytes(
    JNIEnv*, jclass) {
    return static_cast<jint>(sc::getStaticSlabSlotBytes());
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_beginFrameSlot(
    JNIEnv*, jclass, jint slotHint) {
    return static_cast<jint>(sc::beginFrameSlot(slotHint));
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_submitStaticTerrainCopies(
    JNIEnv* env, jclass, jint slabSlot,
    jint sectionOpCount, jobject sectionOpsBuf,
    jint copyOpCount, jobject copyOpsBuf) {
    const sc::SceneSectionOp* secPtr = nullptr;
    if (sectionOpCount > 0 && sectionOpsBuf) {
        void* p = env->GetDirectBufferAddress(sectionOpsBuf);
        jlong cap = env->GetDirectBufferCapacity(sectionOpsBuf);
        if (!p || cap < static_cast<jlong>(sectionOpCount) * static_cast<jlong>(sizeof(sc::SceneSectionOp))) {
            return 0;
        }
        secPtr = static_cast<const sc::SceneSectionOp*>(p);
    }

    const sc::SceneCopyOp* copyPtr = nullptr;
    if (copyOpCount > 0 && copyOpsBuf) {
        void* p = env->GetDirectBufferAddress(copyOpsBuf);
        jlong cap = env->GetDirectBufferCapacity(copyOpsBuf);
        if (!p || cap < static_cast<jlong>(copyOpCount) * static_cast<jlong>(sizeof(sc::SceneCopyOp))) {
            return 0;
        }
        copyPtr = static_cast<const sc::SceneCopyOp*>(p);
    }

    return static_cast<jlong>(
        sc::submitStaticTerrainCopies(slabSlot, sectionOpCount, secPtr, copyOpCount, copyPtr));
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_pollCompletedStaticCopies(
    JNIEnv*, jclass) {
    return static_cast<jint>(sc::pollCompletedStaticCopies());
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_submitStaticTerrainCopiesToActiveTerrain(
    JNIEnv* env, jclass, jlong cmdCtx, jint slabSlot,
    jint sectionOpCount, jobject sectionOpsBuf,
    jint copyOpCount, jobject copyOpsBuf) {
    const sc::SceneSectionOp* secPtr = nullptr;
    if (sectionOpCount > 0 && sectionOpsBuf) {
        void* p = env->GetDirectBufferAddress(sectionOpsBuf);
        jlong cap = env->GetDirectBufferCapacity(sectionOpsBuf);
        if (!p || cap < static_cast<jlong>(sectionOpCount) * static_cast<jlong>(sizeof(sc::SceneSectionOp))) {
            return 0;
        }
        secPtr = static_cast<const sc::SceneSectionOp*>(p);
    }

    const sc::SceneCopyOp* copyPtr = nullptr;
    if (copyOpCount > 0 && copyOpsBuf) {
        void* p = env->GetDirectBufferAddress(copyOpsBuf);
        jlong cap = env->GetDirectBufferCapacity(copyOpsBuf);
        if (!p || cap < static_cast<jlong>(copyOpCount) * static_cast<jlong>(sizeof(sc::SceneCopyOp))) {
            return 0;
        }
        copyPtr = static_cast<const sc::SceneCopyOp*>(p);
    }

    return static_cast<jlong>(sc::submitStaticTerrainCopiesToActiveTerrain(
        toCtx(cmdCtx), slabSlot, sectionOpCount, secPtr, copyOpCount, copyPtr));
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_flushPendingStaticCopies(
    JNIEnv*, jclass, jlong cmdCtx) {
    sc::flushPendingStaticCopies(toCtx(cmdCtx));
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_runPrologue(
    JNIEnv*, jclass, jlong cmdCtx, jlong depthTexHandle, jint depthW, jint depthH,
    jint maxSectionCount, jboolean flushTerrain, jboolean flushEntities, jboolean flushItems) {
    sc::FramePrologueParams params{};
    params.depthTex = reinterpret_cast<dx12mc::Dx12Object*>(static_cast<uintptr_t>(depthTexHandle));
    params.depthW = static_cast<int>(depthW);
    params.depthH = static_cast<int>(depthH);
    params.maxSectionCount = static_cast<int>(maxSectionCount);
    params.flushTerrainUploads = (flushTerrain == JNI_TRUE);
    params.flushEntityUploads = (flushEntities == JNI_TRUE);
    params.flushItemUploads = (flushItems == JNI_TRUE);
    return sc::runPrologue(toCtx(cmdCtx), params) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_executeFrameGraph(
    JNIEnv*, jclass,
    jlong cmdCtx, jint frameSlot, jlong colorTex, jlong depthTex,
    jint width, jint height, jint cmdCount, jint cmdOffset) {
    if (cmdOffset < 0 || cmdCount < 0) return JNI_FALSE;
    dx12mc::Dx12Object* colorObj = (colorTex != 0)
        ? reinterpret_cast<dx12mc::Dx12Object*>(static_cast<uintptr_t>(colorTex))
        : nullptr;
    dx12mc::Dx12Object* depthObj = (depthTex != 0)
        ? reinterpret_cast<dx12mc::Dx12Object*>(static_cast<uintptr_t>(depthTex))
        : nullptr;
    return sc::executeFrameGraph(
        toCtx(cmdCtx), frameSlot,
        static_cast<uint64_t>(cmdOffset), static_cast<uint64_t>(cmdCount),
        colorObj, depthObj, width, height) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_getLastCopyFence(
    JNIEnv*, jclass) {
    return static_cast<jlong>(sc::getLastCopyFence());
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_getCompletedCopyFence(
    JNIEnv*, jclass) {
    return static_cast<jlong>(sc::getCompletedCopyFence());
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_getValidSectionCount(
    JNIEnv*, jclass) {
    return static_cast<jint>(sc::getValidSectionCount());
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_getPendingCopySectionCount(
    JNIEnv*, jclass) {
    return static_cast<jint>(sc::getPendingCopySectionCount());
}

JNIEXPORT jstring JNICALL Java_com_xgdt_dx12_dx12_Dx12SceneNative_getLastError(
    JNIEnv* env, jclass) {
    return env->NewStringUTF(sc::getLastError().c_str());
}

}  // extern "C"
