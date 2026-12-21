// JNI bridge for com.xgdt.dx12.dx12.Dx12GpuAnimTexNative.
#include <jni.h>

#include <cstdint>

#include "dx12_device.h"
#include "dx12_gpu_anim_tex.h"

namespace gat = dx12mc::gpu_anim_tex;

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

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_init(
    JNIEnv*, jclass, jint maxUpdatesPerDispatch) {
    uint32_t maxU = (maxUpdatesPerDispatch > 0)
        ? static_cast<uint32_t>(maxUpdatesPerDispatch)
        : gat::kDefaultMaxUpdatesPerDispatch;
    return gat::init(maxU) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_shutdown(
    JNIEnv*, jclass) {
    gat::shutdown();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_isReady(
    JNIEnv*, jclass) {
    return gat::isReady() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_registerFrameTex(
    JNIEnv*, jclass, jlong texViewHandle) {
    uint32_t slot = gat::registerFrameTex(toObj(texViewHandle));
    return (slot == UINT32_MAX) ? static_cast<jint>(-1) : static_cast<jint>(slot);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_clearFrameCache(
    JNIEnv*, jclass) {
    gat::clearFrameCache();
}

JNIEXPORT jlong JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_getCacheGeneration(
    JNIEnv*, jclass) {
    return static_cast<jlong>(gat::getCacheGeneration());
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_dispatchAtlasUpdates(
    JNIEnv* env, jclass, jlong ctx,
    jlong atlasTexHandle, jint mipLevel,
    jobject updatesBuf, jint srcOffset, jint count) {
    if (count <= 0 || mipLevel < 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, updatesBuf, srcOffset, avail);
    if (!ptr) return JNI_FALSE;
    jlong needed = static_cast<jlong>(count) * static_cast<jlong>(sizeof(gat::AnimSpriteUpdate));
    if (avail < needed) return JNI_FALSE;

    return gat::dispatchAtlasUpdates(
        toCtx(ctx),
        toObj(atlasTexHandle),
        static_cast<uint32_t>(mipLevel),
        reinterpret_cast<const gat::AnimSpriteUpdate*>(ptr),
        static_cast<uint32_t>(count)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_dispatchAtlasUpdatesEx(
    JNIEnv* env, jclass, jlong ctx,
    jlong atlasTexHandle, jint mipLevel,
    jobject updatesBuf, jint srcOffset, jint count, jboolean keepAtlasInUav) {
    if (count <= 0 || mipLevel < 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, updatesBuf, srcOffset, avail);
    if (!ptr) return JNI_FALSE;
    jlong needed = static_cast<jlong>(count) * static_cast<jlong>(sizeof(gat::AnimSpriteUpdate));
    if (avail < needed) return JNI_FALSE;

    return gat::dispatchAtlasUpdatesEx(
        toCtx(ctx),
        toObj(atlasTexHandle),
        static_cast<uint32_t>(mipLevel),
        reinterpret_cast<const gat::AnimSpriteUpdate*>(ptr),
        static_cast<uint32_t>(count),
        keepAtlasInUav == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuAnimTexNative_finalizeAtlas(
    JNIEnv*, jclass, jlong ctx, jlong atlasTexHandle) {
    gat::finalizeAtlas(toCtx(ctx), toObj(atlasTexHandle));
}

}  // extern "C"
