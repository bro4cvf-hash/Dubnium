#pragma once

// Pure native C++ batched ModelPart hierarchy pose evaluator (Wave 2).
// Zero D3D12 / JNI dependencies; compiles standalone with MSVC /W3 /std:c++17 /MD.
// Matches GpuEntityPartWalker.java math order bit-for-bit:
//   translate(tx / 16, ty / 16, tz / 16) -> rotationZYX(zRot, yRot, xRot) -> scale(xScale, yScale, zScale)

#include <cstddef>
#include <cstdint>
#include <vector>

#include "dx12_gpu_entities.h"

namespace dx12mc::gpu_entities {

// Bit 31 of GpuPartPoseCmd::flags: evaluate transform into scratch stack for children,
// do NOT emit a GpuEntityPartInstance. Bits 0..7 are reserved for kEntityFlag*.
inline constexpr uint32_t kPoseFlagSkipDraw = 1u << 31;
inline constexpr uint32_t kPoseEmitMask     = ~kPoseFlagSkipDraw;

// 96-byte per-part pose command in topological order (parents precede children).
struct GpuPartPoseCmd {
    int32_t parentIdx;          // -1 = child of rootMats4x3[rootIdx], else earlier cmd index
    int32_t rootIdx;            // index into rootMats4x3 (each root is 12 floats row-major 3x4)
    float tx, ty, tz;           // raw ModelPart x, y, z (multiplied by 1/16 in C++)
    float xRot, yRot, zRot;     // radians (ZYX Euler order)
    float xScale, yScale, zScale;
    uint32_t tintColor;         // ARGB8 packed (0xAARRGGBB)
    uint32_t lightOverlay;      // (lmU) | (lmV << 8) | (ovU << 16) | (ovV << 24)
    uint32_t skinIndex;         // bindless Texture2D slot
    uint32_t flags;             // kEntityFlag* | optional kPoseFlagSkipDraw (bit 31)
    uint32_t baseIndex;
    uint32_t indexCount;
    int32_t baseVertex;
    float uvU0, uvV0, uvU1, uvV1;
    uint32_t entityBiasBucket;
    uint32_t _pad;
};
static_assert(sizeof(GpuPartPoseCmd) == 96, "GpuPartPoseCmd must be 96 bytes");
static_assert(offsetof(GpuPartPoseCmd, parentIdx) == 0, "parentIdx offset");
static_assert(offsetof(GpuPartPoseCmd, rootIdx) == 4, "rootIdx offset");
static_assert(offsetof(GpuPartPoseCmd, tx) == 8, "tx offset");
static_assert(offsetof(GpuPartPoseCmd, xRot) == 20, "xRot offset");
static_assert(offsetof(GpuPartPoseCmd, xScale) == 32, "xScale offset");
static_assert(offsetof(GpuPartPoseCmd, tintColor) == 44, "tintColor offset");
static_assert(offsetof(GpuPartPoseCmd, lightOverlay) == 48, "lightOverlay offset");
static_assert(offsetof(GpuPartPoseCmd, skinIndex) == 52, "skinIndex offset");
static_assert(offsetof(GpuPartPoseCmd, flags) == 56, "flags offset");
static_assert(offsetof(GpuPartPoseCmd, baseIndex) == 60, "baseIndex offset");
static_assert(offsetof(GpuPartPoseCmd, indexCount) == 64, "indexCount offset");
static_assert(offsetof(GpuPartPoseCmd, baseVertex) == 68, "baseVertex offset");
static_assert(offsetof(GpuPartPoseCmd, uvU0) == 72, "uvU0 offset");
static_assert(offsetof(GpuPartPoseCmd, entityBiasBucket) == 88, "entityBiasBucket offset");
static_assert(offsetof(GpuPartPoseCmd, _pad) == 92, "_pad offset");

inline constexpr size_t kPoseTrigCacheSize = 256;

struct PoseTrigCacheEntry {
    uint32_t bx, by, bz;
    uint32_t valid;
    float r00, r01, r02;
    float r10, r11, r12;
    float r20, r21, r22;
};

// Reusable scratch buffers to keep per-frame evaluation allocation-free.
struct PoseEvalScratch {
    std::vector<float> matStack;
    std::vector<PoseTrigCacheEntry> trigCache;

    void resetTrigCache() {
        for (auto& e : trigCache) {
            e.valid = 0;
        }
    }
};

// Evaluate a topological batch of ModelPart pose commands into GpuEntityPartInstance records.
// Returns the number of emitted instances, or -1 on invalid args / insufficient outCap.
int evalPartPoseBatch(const float* rootMats4x3, int rootCount,
                      const GpuPartPoseCmd* cmds, int cmdCount,
                      GpuEntityPartInstance* outInstances, int outCap,
                      PoseEvalScratch& scratch);

// Same as evalPartPoseBatch, using a direct-mapped 256-entry exact-bitwise (xRot, yRot, zRot)
// rotation-matrix cache inside scratch to skip redundant sinf/cosf calls with zero precision loss.
// If outTrigHits is non-null, writes the number of cache hits for this batch.
int evalPartPoseBatchCached(const float* rootMats4x3, int rootCount,
                            const GpuPartPoseCmd* cmds, int cmdCount,
                            GpuEntityPartInstance* outInstances, int outCap,
                            PoseEvalScratch& scratch,
                            uint64_t* outTrigHits = nullptr);

}  // namespace dx12mc::gpu_entities
