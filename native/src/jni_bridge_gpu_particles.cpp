// JNI bridge for com.xgdt.dx12.dx12.Dx12GpuParticlesNative.
#include <jni.h>

#include <cstdint>
#include <cstring>

#include "dx12_device.h"
#include "dx12_gpu_particles.h"

namespace gp = dx12mc::gpu_particles;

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

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuParticlesNative_init(
    JNIEnv*, jclass, jint maxParticlesPerFrame) {
    uint32_t maxP = (maxParticlesPerFrame > 0)
        ? static_cast<uint32_t>(maxParticlesPerFrame)
        : gp::kDefaultMaxParticlesPerFrame;
    return gp::init(maxP) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuParticlesNative_shutdown(
    JNIEnv*, jclass) {
    gp::shutdown();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuParticlesNative_isReady(
    JNIEnv*, jclass) {
    return gp::isReady() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuParticlesNative_beginFrame(
    JNIEnv*, jclass) {
    gp::beginFrame();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuParticlesNative_setFrameUniforms(
    JNIEnv* env, jclass, jlong ctx, jobject buf, jint srcOffset) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || avail < static_cast<jlong>(sizeof(gp::GpuParticleFrameUniforms))) return JNI_FALSE;
    gp::GpuParticleFrameUniforms u{};
    std::memcpy(&u, ptr, sizeof(gp::GpuParticleFrameUniforms));
    return gp::setFrameUniforms(toCtx(ctx), u) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuParticlesNative_renderBatch(
    JNIEnv* env, jclass, jlong ctx,
    jobject instBuf, jint srcOffset, jint count,
    jlong atlasTexHandle, jlong lightmapTexHandle,
    jboolean translucent, jboolean hasDepth, jboolean flipY,
    jint width, jint height) {
    if (count <= 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, instBuf, srcOffset, avail);
    if (!ptr) return JNI_FALSE;
    jlong needed = static_cast<jlong>(count) * static_cast<jlong>(sizeof(gp::GpuParticleInstance));
    if (avail < needed) return JNI_FALSE;

    uint32_t w = (width > 0) ? static_cast<uint32_t>(width) : 0u;
    uint32_t h = (height > 0) ? static_cast<uint32_t>(height) : 0u;
    return gp::renderBatch(
        toCtx(ctx),
        reinterpret_cast<const gp::GpuParticleInstance*>(ptr),
        static_cast<uint32_t>(count),
        toObj(atlasTexHandle),
        toObj(lightmapTexHandle),
        translucent == JNI_TRUE,
        hasDepth == JNI_TRUE,
        flipY == JNI_TRUE,
        w, h) ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
