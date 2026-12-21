// Internal helpers shared across jni_bridge_p5*.cpp translation units.
#pragma once

#include <jni.h>

#include <cstdint>

#include "dx12_device.h"

namespace dx12mc_jni_p5 {

inline dx12mc::Dx12Surface* toSurface(jlong handle) {
    return reinterpret_cast<dx12mc::Dx12Surface*>(static_cast<uintptr_t>(handle));
}

inline dx12mc::CommandContext* toCtx(jlong handle) {
    return reinterpret_cast<dx12mc::CommandContext*>(static_cast<uintptr_t>(handle));
}

inline dx12mc::Dx12Object* toObject(jlong handle) {
    return reinterpret_cast<dx12mc::Dx12Object*>(static_cast<uintptr_t>(handle));
}

}  // namespace dx12mc_jni_p5
