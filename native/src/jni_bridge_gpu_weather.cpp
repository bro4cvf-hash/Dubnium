// JNI bridge for com.xgdt.dx12.dx12.Dx12GpuWeatherNative.
#include <jni.h>

#include <cstdint>
#include <cstring>

#include "dx12_device.h"
#include "dx12_gpu_weather.h"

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

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuWeatherNative_init(
    JNIEnv*, jclass, jint maxColumns) {
    uint32_t mc = (maxColumns > 0) ? static_cast<uint32_t>(maxColumns) : gw::kDefaultMaxColumns;
    return gw::init(mc) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuWeatherNative_shutdown(
    JNIEnv*, jclass) {
    gw::shutdown();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuWeatherNative_isReady(
    JNIEnv*, jclass) {
    return gw::isReady() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuWeatherNative_beginFrame(
    JNIEnv*, jclass) {
    gw::beginFrame();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuWeatherNative_setFrameUniforms(
    JNIEnv* env, jclass, jlong ctx, jobject buf, jint srcOffset) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || avail < static_cast<jlong>(sizeof(gw::GpuWeatherFrameUniforms))) return JNI_FALSE;
    gw::GpuWeatherFrameUniforms u{};
    std::memcpy(&u, ptr, sizeof(gw::GpuWeatherFrameUniforms));
    return gw::setFrameUniforms(toCtx(ctx), u) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuWeatherNative_renderColumns(
    JNIEnv* env, jclass, jlong ctx,
    jobject colBuf, jint srcOffset, jint count,
    jlong weatherTexHandle, jlong lightmapTexHandle,
    jboolean hasDepth, jboolean flipY,
    jint width, jint height) {
    if (count <= 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, colBuf, srcOffset, avail);
    if (!ptr) return JNI_FALSE;
    jlong needed = static_cast<jlong>(count) * static_cast<jlong>(sizeof(gw::GpuWeatherColumn));
    if (avail < needed) return JNI_FALSE;

    uint32_t w = (width > 0) ? static_cast<uint32_t>(width) : 0u;
    uint32_t h = (height > 0) ? static_cast<uint32_t>(height) : 0u;
    return gw::renderColumns(
        toCtx(ctx),
        reinterpret_cast<const gw::GpuWeatherColumn*>(ptr),
        static_cast<uint32_t>(count),
        toObj(weatherTexHandle),
        toObj(lightmapTexHandle),
        hasDepth == JNI_TRUE,
        flipY == JNI_TRUE,
        w, h) ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
