#include "dx12_gpu_entities_pose.h"

#include <cmath>
#include <cstdint>
#include <cstring>

namespace dx12mc::gpu_entities {

namespace {

constexpr float kInv16 = 1.0f / 16.0f;

inline uint32_t floatBits(float v) {
    uint32_t bits = 0;
    std::memcpy(&bits, &v, sizeof(bits));
    return bits;
}

inline size_t hashRotBits(uint32_t bx, uint32_t by, uint32_t bz) {
    uint32_t h = bx * 0x9E3779B1u;
    h ^= by * 0x85EBCA77u;
    h ^= bz * 0xC2B2AE3Du;
    h ^= h >> 16;
    return static_cast<size_t>(h & (kPoseTrigCacheSize - 1));
}

inline void computeRotZYX(float xRot, float yRot, float zRot,
                          float& r00, float& r01, float& r02,
                          float& r10, float& r11, float& r12,
                          float& r20, float& r21, float& r22) {
    const float cx = std::cosf(xRot);
    const float sx = std::sinf(xRot);
    const float cy = std::cosf(yRot);
    const float sy = std::sinf(yRot);
    const float cz = std::cosf(zRot);
    const float sz = std::sinf(zRot);

    r00 = cy * cz;
    r01 = cz * sy * sx - sz * cx;
    r02 = cz * sy * cx + sz * sx;
    r10 = cy * sz;
    r11 = sz * sy * sx + cz * cx;
    r12 = sz * sy * cx - cz * sx;
    r20 = -sy;
    r21 = cy * sx;
    r22 = cy * cx;
}

inline void emitInstance(const GpuPartPoseCmd& cmd,
                           float cm00, float cm01, float cm02, float cm03,
                           float cm10, float cm11, float cm12, float cm13,
                           float cm20, float cm21, float cm22, float cm23,
                           GpuEntityPartInstance& dst) {
    dst.m00 = cm00; dst.m01 = cm01; dst.m02 = cm02; dst.m03 = cm03;
    dst.m10 = cm10; dst.m11 = cm11; dst.m12 = cm12; dst.m13 = cm13;
    dst.m20 = cm20; dst.m21 = cm21; dst.m22 = cm22; dst.m23 = cm23;
    dst.tintColor        = cmd.tintColor;
    dst.lightOverlay     = cmd.lightOverlay;
    dst.skinIndex        = cmd.skinIndex;
    dst.flags            = cmd.flags & kPoseEmitMask;
    dst.baseIndex        = cmd.baseIndex;
    dst.indexCount       = cmd.indexCount;
    dst.baseVertex       = cmd.baseVertex;
    dst.uvU0             = cmd.uvU0;
    dst.uvV0             = cmd.uvV0;
    dst.uvU1             = cmd.uvU1;
    dst.uvV1             = cmd.uvV1;
    dst.entityBiasBucket = cmd.entityBiasBucket;
}

template <bool UseTrigCache>
int evalPartPoseBatchImpl(const float* rootMats4x3, int rootCount,
                          const GpuPartPoseCmd* cmds, int cmdCount,
                          GpuEntityPartInstance* outInstances, int outCap,
                          PoseEvalScratch& scratch,
                          uint64_t* outTrigHits) {
    if (outTrigHits != nullptr) {
        *outTrigHits = 0;
    }
    if (rootCount < 0 || cmdCount < 0 || outCap < 0) {
        return -1;
    }
    if (cmdCount == 0) {
        return 0;
    }
    if (cmds == nullptr || (rootCount > 0 && rootMats4x3 == nullptr) ||
        (outCap > 0 && outInstances == nullptr)) {
        return -1;
    }

    const size_t neededFloats = static_cast<size_t>(cmdCount) * 12u;
    if (scratch.matStack.size() < neededFloats) {
        scratch.matStack.resize(neededFloats);
    }
    if constexpr (UseTrigCache) {
        if (scratch.trigCache.size() != kPoseTrigCacheSize) {
            scratch.trigCache.assign(kPoseTrigCacheSize, PoseTrigCacheEntry{});
        }
    }

    float* stack = scratch.matStack.data();
    PoseTrigCacheEntry* cache = UseTrigCache ? scratch.trigCache.data() : nullptr;
    uint64_t trigHits = 0;
    int emitted = 0;

    for (int i = 0; i < cmdCount; ++i) {
        const GpuPartPoseCmd& cmd = cmds[i];
        const float* pm = nullptr;
        if (cmd.parentIdx < 0) {
            if (cmd.rootIdx < 0 || cmd.rootIdx >= rootCount) {
                return -1;
            }
            pm = rootMats4x3 + static_cast<size_t>(cmd.rootIdx) * 12u;
        } else {
            if (cmd.parentIdx >= i) {
                return -1;
            }
            pm = stack + static_cast<size_t>(cmd.parentIdx) * 12u;
        }

        const float pm00 = pm[0], pm01 = pm[1], pm02 = pm[2],  pm03 = pm[3];
        const float pm10 = pm[4], pm11 = pm[5], pm12 = pm[6],  pm13 = pm[7];
        const float pm20 = pm[8], pm21 = pm[9], pm22 = pm[10], pm23 = pm[11];

        // 1. translate(x/16, y/16, z/16)
        const float tx = cmd.tx * kInv16;
        const float ty = cmd.ty * kInv16;
        const float tz = cmd.tz * kInv16;
        const float cm03 = pm00 * tx + pm01 * ty + pm02 * tz + pm03;
        const float cm13 = pm10 * tx + pm11 * ty + pm12 * tz + pm13;
        const float cm23 = pm20 * tx + pm21 * ty + pm22 * tz + pm23;

        // 2. rotationZYX(zRot, yRot, xRot)
        float cm00, cm01, cm02, cm10, cm11, cm12, cm20, cm21, cm22;
        if (cmd.xRot != 0.0f || cmd.yRot != 0.0f || cmd.zRot != 0.0f) {
            float r00, r01, r02, r10, r11, r12, r20, r21, r22;
            if constexpr (UseTrigCache) {
                const uint32_t bx = floatBits(cmd.xRot);
                const uint32_t by = floatBits(cmd.yRot);
                const uint32_t bz = floatBits(cmd.zRot);
                PoseTrigCacheEntry& slot = cache[hashRotBits(bx, by, bz)];
                if (slot.valid != 0 && slot.bx == bx && slot.by == by && slot.bz == bz) {
                    r00 = slot.r00; r01 = slot.r01; r02 = slot.r02;
                    r10 = slot.r10; r11 = slot.r11; r12 = slot.r12;
                    r20 = slot.r20; r21 = slot.r21; r22 = slot.r22;
                    ++trigHits;
                } else {
                    computeRotZYX(cmd.xRot, cmd.yRot, cmd.zRot,
                                  r00, r01, r02, r10, r11, r12, r20, r21, r22);
                    slot.bx = bx; slot.by = by; slot.bz = bz; slot.valid = 1;
                    slot.r00 = r00; slot.r01 = r01; slot.r02 = r02;
                    slot.r10 = r10; slot.r11 = r11; slot.r12 = r12;
                    slot.r20 = r20; slot.r21 = r21; slot.r22 = r22;
                }
            } else {
                computeRotZYX(cmd.xRot, cmd.yRot, cmd.zRot,
                              r00, r01, r02, r10, r11, r12, r20, r21, r22);
            }

            cm00 = pm00 * r00 + pm01 * r10 + pm02 * r20;
            cm01 = pm00 * r01 + pm01 * r11 + pm02 * r21;
            cm02 = pm00 * r02 + pm01 * r12 + pm02 * r22;
            cm10 = pm10 * r00 + pm11 * r10 + pm12 * r20;
            cm11 = pm10 * r01 + pm11 * r11 + pm12 * r21;
            cm12 = pm10 * r02 + pm11 * r12 + pm12 * r22;
            cm20 = pm20 * r00 + pm21 * r10 + pm22 * r20;
            cm21 = pm20 * r01 + pm21 * r11 + pm22 * r21;
            cm22 = pm20 * r02 + pm21 * r12 + pm22 * r22;
        } else {
            cm00 = pm00; cm01 = pm01; cm02 = pm02;
            cm10 = pm10; cm11 = pm11; cm12 = pm12;
            cm20 = pm20; cm21 = pm21; cm22 = pm22;
        }

        // 3. scale(xScale, yScale, zScale)
        if (cmd.xScale != 1.0f || cmd.yScale != 1.0f || cmd.zScale != 1.0f) {
            const float xs = cmd.xScale;
            const float ys = cmd.yScale;
            const float zs = cmd.zScale;
            cm00 *= xs; cm10 *= xs; cm20 *= xs;
            cm01 *= ys; cm11 *= ys; cm21 *= ys;
            cm02 *= zs; cm12 *= zs; cm22 *= zs;
        }

        float* cm = stack + static_cast<size_t>(i) * 12u;
        cm[0] = cm00; cm[1] = cm01; cm[2]  = cm02; cm[3]  = cm03;
        cm[4] = cm10; cm[5] = cm11; cm[6]  = cm12; cm[7]  = cm13;
        cm[8] = cm20; cm[9] = cm21; cm[10] = cm22; cm[11] = cm23;

        if ((cmd.flags & kPoseFlagSkipDraw) == 0 && cmd.indexCount > 0) {
            if (emitted >= outCap) {
                return -1;
            }
            emitInstance(cmd, cm00, cm01, cm02, cm03, cm10, cm11, cm12, cm13,
                         cm20, cm21, cm22, cm23, outInstances[emitted]);
            ++emitted;
        }
    }

    if (outTrigHits != nullptr) {
        *outTrigHits = trigHits;
    }
    return emitted;
}

}  // namespace

int evalPartPoseBatch(const float* rootMats4x3, int rootCount,
                      const GpuPartPoseCmd* cmds, int cmdCount,
                      GpuEntityPartInstance* outInstances, int outCap,
                      PoseEvalScratch& scratch) {
    return evalPartPoseBatchImpl<false>(rootMats4x3, rootCount, cmds, cmdCount,
                                        outInstances, outCap, scratch, nullptr);
}

int evalPartPoseBatchCached(const float* rootMats4x3, int rootCount,
                            const GpuPartPoseCmd* cmds, int cmdCount,
                            GpuEntityPartInstance* outInstances, int outCap,
                            PoseEvalScratch& scratch,
                            uint64_t* outTrigHits) {
    return evalPartPoseBatchImpl<true>(rootMats4x3, rootCount, cmds, cmdCount,
                                       outInstances, outCap, scratch, outTrigHits);
}

}  // namespace dx12mc::gpu_entities
