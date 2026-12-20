// JNI bridge for com.xgdt.dx12.dx12.Dx12GpuUiTextNative.
#include <jni.h>

#include <cstdint>
#include <cstring>

#include "dx12_device.h"
#include "dx12_gpu_ui_text.h"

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

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_init(
    JNIEnv*, jclass, jint maxGlyphs, jint maxUiQuads) {
    uint32_t mg = (maxGlyphs > 0) ? static_cast<uint32_t>(maxGlyphs) : gut::kDefaultMaxGlyphs;
    uint32_t mq = (maxUiQuads > 0) ? static_cast<uint32_t>(maxUiQuads) : gut::kDefaultMaxUiQuads;
    return gut::init(mg, mq) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_shutdown(
    JNIEnv*, jclass) {
    gut::shutdown();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_isReady(
    JNIEnv*, jclass) {
    return gut::isReady() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_beginFrame(
    JNIEnv*, jclass) {
    gut::beginFrame();
}

JNIEXPORT jint JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_registerUiTex(
    JNIEnv*, jclass, jlong texViewHandle) {
    uint32_t slot = gut::registerUiTex(toObj(texViewHandle));
    return static_cast<jint>(slot);
}

JNIEXPORT void JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_clearUiTexCache(
    JNIEnv*, jclass) {
    gut::clearUiTexCache();
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_setFrameUniforms(
    JNIEnv* env, jclass, jlong ctx, jobject buf, jint srcOffset) {
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, buf, srcOffset, avail);
    if (!ptr || avail < static_cast<jlong>(sizeof(gut::GpuUiTextFrameUniforms))) return JNI_FALSE;
    gut::GpuUiTextFrameUniforms u{};
    std::memcpy(&u, ptr, sizeof(gut::GpuUiTextFrameUniforms));
    return gut::setFrameUniforms(toCtx(ctx), u) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_renderGlyphs(
    JNIEnv* env, jclass, jlong ctx,
    jobject instBuf, jint srcOffset, jint count,
    jlong fontTexHandle, jlong lightmapTexHandle,
    jboolean seeThrough, jboolean hasDepth, jboolean flipY,
    jint width, jint height) {
    if (count <= 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, instBuf, srcOffset, avail);
    if (!ptr) return JNI_FALSE;
    jlong needed = static_cast<jlong>(count) * static_cast<jlong>(sizeof(gut::GpuGlyphInstance));
    if (avail < needed) return JNI_FALSE;

    uint32_t w = (width > 0) ? static_cast<uint32_t>(width) : 0u;
    uint32_t h = (height > 0) ? static_cast<uint32_t>(height) : 0u;
    return gut::renderGlyphs(
        toCtx(ctx),
        reinterpret_cast<const gut::GpuGlyphInstance*>(ptr),
        static_cast<uint32_t>(count),
        toObj(fontTexHandle),
        toObj(lightmapTexHandle),
        seeThrough == JNI_TRUE,
        hasDepth == JNI_TRUE,
        flipY == JNI_TRUE,
        w, h) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_xgdt_dx12_dx12_Dx12GpuUiTextNative_renderUiQuads(
    JNIEnv* env, jclass, jlong ctx,
    jobject instBuf, jint srcOffset, jint count,
    jint width, jint height, jboolean hasDepth) {
    if (count <= 0) return JNI_FALSE;
    jlong avail = 0;
    const uint8_t* ptr = directBufferPtr(env, instBuf, srcOffset, avail);
    if (!ptr) return JNI_FALSE;
    jlong needed = static_cast<jlong>(count) * static_cast<jlong>(sizeof(gut::GpuUiQuadInstance));
    if (avail < needed) return JNI_FALSE;

    uint32_t w = (width > 0) ? static_cast<uint32_t>(width) : 0u;
    uint32_t h = (height > 0) ? static_cast<uint32_t>(height) : 0u;
    return gut::renderUiQuads(
        toCtx(ctx),
        reinterpret_cast<const gut::GpuUiQuadInstance*>(ptr),
        static_cast<uint32_t>(count),
        w, h, hasDepth == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
