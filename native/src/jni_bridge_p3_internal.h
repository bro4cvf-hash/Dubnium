// Internal helpers shared across jni_bridge_p3*.cpp translation units.
#pragma once

#include <jni.h>

#include <string>

#include "dx12_device.h"

namespace dx12mc_jni_p3 {

// 句柄（Java long）<-> Dx12Object*
inline dx12mc::Dx12Object* fromHandle(jlong h) {
    return reinterpret_cast<dx12mc::Dx12Object*>(h);
}

inline void throwJava(JNIEnv* env, const std::string& message) {
    jclass ex = env->FindClass("java/lang/IllegalStateException");
    if (ex) env->ThrowNew(ex, message.c_str());
}

}  // namespace dx12mc_jni_p3
