// Diagnostics and translucent back-to-front sorting for dx12_gpu_entities.

#include "dx12_gpu_entities_internal.h"

#include <algorithm>
#include <cstddef>
#include <cstring>
#include <limits>
#include <vector>

namespace dx12mc::gpu_entities {

int getActiveSkinCount() {
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    return gState.activeSkinCount;
}

int getArenaUsedVertices() {
    TimedLockGuard lock(gState.mutex, kMtxEntities);
    return gState.usedVertices;
}

const std::string& getLastError() {
    return gState.lastError;
}

namespace {
struct TranslucentSortKey {
    float distSq;
    int idx;
};
}  // namespace

bool sortTranslucentBackToFront(const uint8_t* src, size_t srcByteCap,
                                uint8_t* dst, size_t dstByteCap,
                                int count,
                                bool* outAlreadySorted) {
    if (outAlreadySorted) *outAlreadySorted = false;
    if (count < 0 || !src || !dst) return false;

    constexpr size_t kRecordBytes = sizeof(GpuDynamicPartInstance);
    static_assert(kRecordBytes == 64, "GpuDynamicPartInstance must be 64 bytes");
    static_assert(offsetof(GpuDynamicPartInstance, m03) == 12, "m03 offset must be 12");
    static_assert(offsetof(GpuDynamicPartInstance, m13) == 28, "m13 offset must be 28");
    static_assert(offsetof(GpuDynamicPartInstance, m23) == 44, "m23 offset must be 44");

    if (static_cast<size_t>(count) > std::numeric_limits<size_t>::max() / kRecordBytes) {
        return false;
    }
    const size_t totalBytes = static_cast<size_t>(count) * kRecordBytes;
    if (srcByteCap < totalBytes || dstByteCap < totalBytes) return false;

    if (count <= 1) {
        if (outAlreadySorted) {
            *outAlreadySorted = true;
        } else if (count == 1 && src != dst) {
            std::memcpy(dst, src, kRecordBytes);
        }
        return true;
    }

    thread_local std::vector<TranslucentSortKey> tlsKeys;
    thread_local std::vector<uint8_t> tlsScratch;

    tlsKeys.resize(static_cast<size_t>(count));
    bool alreadySorted = true;
    float prev = std::numeric_limits<float>::infinity();
    for (int i = 0; i < count; ++i) {
        const uint8_t* rec = src + static_cast<size_t>(i) * kRecordBytes;
        float m03 = 0.0f, m13 = 0.0f, m23 = 0.0f;
        std::memcpy(&m03, rec + 12, sizeof(float));
        std::memcpy(&m13, rec + 28, sizeof(float));
        std::memcpy(&m23, rec + 44, sizeof(float));
        float d = m03 * m03 + m13 * m13 + m23 * m23;
        if (d != d) d = 0.0f;
        tlsKeys[static_cast<size_t>(i)] = { d, i };
        if (d > prev) {
            alreadySorted = false;
        }
        prev = d;
    }

    if (alreadySorted) {
        if (outAlreadySorted) {
            *outAlreadySorted = true;
        } else if (src != dst) {
            std::memmove(dst, src, totalBytes);
        }
        return true;
    }

    std::stable_sort(tlsKeys.begin(), tlsKeys.end(),
        [](const TranslucentSortKey& a, const TranslucentSortKey& b) {
            return a.distSq > b.distSq;
        });

    const bool overlaps = (src < dst + totalBytes) && (dst < src + totalBytes);
    uint8_t* writeBase = dst;
    if (overlaps) {
        tlsScratch.resize(totalBytes);
        writeBase = tlsScratch.data();
    }

    for (int outIdx = 0; outIdx < count; ++outIdx) {
        const int srcIdx = tlsKeys[static_cast<size_t>(outIdx)].idx;
        std::memcpy(writeBase + static_cast<size_t>(outIdx) * kRecordBytes,
                    src + static_cast<size_t>(srcIdx) * kRecordBytes,
                    kRecordBytes);
    }

    if (overlaps) {
        std::memcpy(dst, tlsScratch.data(), totalBytes);
    }
    return true;
}

}  // namespace dx12mc::gpu_entities
